package com.kalum.dualoctapad;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Color;
import android.media.AudioAttributes;
import android.media.SoundPool;
import android.media.midi.MidiDevice;
import android.media.midi.MidiDeviceInfo;
import android.media.midi.MidiManager;
import android.media.midi.MidiOutputPort;
import android.media.midi.MidiReceiver;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class MainActivity extends AppCompatActivity {

    private SoundPool soundPool;
    private MidiManager midiManager;
    private final List<MidiOutputPort> openPorts = new ArrayList<>();
    private final List<String> connectedDeviceNames = new ArrayList<>();

    // Key: "channel_note" (e.g., "0_36" for Ch 1, Note 36) -> SoundPool ID
    private final Map<String, Integer> soundIdMap = new HashMap<>();
    // Key: "channel_note" -> Local file path & Display name
    private Map<String, SampleInfo> sampleConfigMap = new HashMap<>();

    private int selectedChannel = 0; // 0 to 15 (Represents MIDI Ch 1 to 16)
    private int pendingNoteToAssign = -1;

    private TextView txtMidiStatus, txtLastHit;
    private Spinner spinnerChannel;
    private NoteAdapter noteAdapter;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());

    public static class SampleInfo {
        public String filePath;
        public String displayName;

        public SampleInfo(String filePath, String displayName) {
            this.filePath = filePath;
            this.displayName = displayName;
        }
    }

    private final ActivityResultLauncher<String[]> filePickerLauncher =
            registerForActivityResult(new ActivityResultContracts.OpenDocument(), uri -> {
                if (uri != null && pendingNoteToAssign != -1) {
                    saveAndLoadWavFile(selectedChannel, pendingNoteToAssign, uri);
                }
            });

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        txtMidiStatus = findViewById(R.id.txtMidiStatus);
        txtLastHit = findViewById(R.id.txtLastHit);
        spinnerChannel = findViewById(R.id.spinnerChannel);
        Button btnRefreshMidi = findViewById(R.id.btnRefreshMidi);
        RecyclerView recyclerNotes = findViewById(R.id.recyclerNotes);

        initSoundPool();
        loadSavedConfig();

        // Setup 16 MIDI Channels Spinner
        List<String> channels = new ArrayList<>();
        for (int i = 1; i <= 16; i++) {
            channels.add("Channel " + i);
        }
        ArrayAdapter<String> spinnerAdapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, channels);
        spinnerAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spinnerChannel.setAdapter(spinnerAdapter);
        spinnerChannel.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (view instanceof TextView) {
                    ((TextView) view).setTextColor(Color.WHITE);
                }
                selectedChannel = position;
                noteAdapter.notifyDataSetChanged();
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {}
        });

        // Setup 128 Notes Grid (8 columns x 16 rows)
        recyclerNotes.setLayoutManager(new GridLayoutManager(this, 8));
        noteAdapter = new NoteAdapter();
        recyclerNotes.setAdapter(noteAdapter);

        btnRefreshMidi.setOnClickListener(v -> scanAndConnectAllMidiDevices());

        setupMidiManager();
    }

    private void initSoundPool() {
        AudioAttributes audioAttributes = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_GAME)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build();

        soundPool = new SoundPool.Builder()
                .setMaxStreams(32)
                .setAudioAttributes(audioAttributes)
                .build();
    }

    private void setupMidiManager() {
        midiManager = (MidiManager) getSystemService(Context.MIDI_SERVICE);
        if (midiManager == null) {
            txtMidiStatus.setText("MIDI Not Supported on this device");
            return;
        }

        midiManager.registerDeviceCallback(new MidiManager.DeviceCallback() {
            @Override
            public void onDeviceAdded(MidiDeviceInfo device) {
                scanAndConnectAllMidiDevices();
            }

            @Override
            public void onDeviceRemoved(MidiDeviceInfo device) {
                scanAndConnectAllMidiDevices();
            }
        }, uiHandler);

        scanAndConnectAllMidiDevices();
    }

    private void scanAndConnectAllMidiDevices() {
        for (MidiOutputPort port : openPorts) {
            try { port.close(); } catch (Exception ignored) {}
        }
        openPorts.clear();
        connectedDeviceNames.clear();

        MidiDeviceInfo[] infos = midiManager.getDevices();
        for (MidiDeviceInfo info : infos) {
            if (info.getOutputPortCount() > 0) {
                String name = info.getProperties().getString(MidiDeviceInfo.PROPERTY_NAME);
                if (name == null) name = "USB MIDI Device";
                final String deviceName = name;

                midiManager.openDevice(info, device -> {
                    if (device != null) {
                        for (int i = 0; i < info.getOutputPortCount(); i++) {
                            MidiOutputPort outputPort = device.openOutputPort(i);
                            if (outputPort != null) {
                                outputPort.connect(new OctapadMidiReceiver(deviceName));
                                openPorts.add(outputPort);
                            }
                        }
                        connectedDeviceNames.add(deviceName);
                        updateMidiStatusUI();
                    }
                }, uiHandler);
            }
        }
        updateMidiStatusUI();
    }

    private void updateMidiStatusUI() {
        uiHandler.post(() -> {
            if (connectedDeviceNames.isEmpty()) {
                txtMidiStatus.setText("Connected Pads (0): No USB Octapad Found");
                txtMidiStatus.setTextColor(Color.parseColor("#FF5252"));
            } else {
                txtMidiStatus.setText("Connected (" + connectedDeviceNames.size() + "): " + String.join(" + ", connectedDeviceNames));
                txtMidiStatus.setTextColor(Color.parseColor("#00E676"));
            }
        });
    }

    private class OctapadMidiReceiver extends MidiReceiver {
        private final String deviceName;

        public OctapadMidiReceiver(String deviceName) {
            this.deviceName = deviceName;
        }

        @Override
        public void onSend(byte[] data, int offset, int count, long timestamp) {
            int index = offset;
            int end = offset + count;

            while (index < end) {
                int statusByte = data[index] & 0xFF;
                int command = statusByte & 0xF0;
                int channel = statusByte & 0x0F; // 0 to 15

                if (command == 0x90 && index + 2 < end) { // Note On
                    int note = data[index + 1] & 0x7F;
                    int velocity = data[index + 2] & 0x7F;
                    if (velocity > 0) {
                        triggerSound(channel, note, velocity, deviceName);
                    }
                    index += 3;
                } else if ((command == 0x80 || command == 0xA0 || command == 0xB0 || command == 0xE0) && index + 2 < end) {
                    index += 3;
                } else if ((command == 0xC0 || command == 0xD0) && index + 1 < end) {
                    index += 2;
                } else {
                    index++;
                }
            }
        }
    }

    private void triggerSound(int channel, int note, int velocity, String deviceName) {
        String key = channel + "_" + note;
        Integer soundId = soundIdMap.get(key);

        if (soundId != null) {
            float vol = Math.max(0.1f, velocity / 127.0f);
            soundPool.play(soundId, vol, vol, 1, 0, 1.0f);
        }

        uiHandler.post(() -> {
            txtLastHit.setText("Device: " + deviceName + " | MIDI Ch: " + (channel + 1) + " | Note: " + note + " | Vel: " + velocity);
            if (selectedChannel == channel) {
                noteAdapter.highlightNote(note);
            }
        });
    }

    private void saveAndLoadWavFile(int channel, int note, Uri uri) {
        try {
            String displayName = getFileNameFromUri(uri);
            File dir = new File(getFilesDir(), "samples");
            if (!dir.exists()) dir.mkdirs();

            String localFileName = "ch" + channel + "_note" + note + ".wav";
            File destFile = new File(dir, localFileName);

            try (InputStream in = getContentResolver().openInputStream(uri);
                 FileOutputStream out = new FileOutputStream(destFile)) {
                byte[] buffer = new byte[4096];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    out.write(buffer, 0, read);
                }
            }

            String key = channel + "_" + note;
            if (soundIdMap.containsKey(key)) {
                soundPool.unload(soundIdMap.get(key));
            }

            int soundId = soundPool.load(destFile.getAbsolutePath(), 1);
            soundIdMap.put(key, soundId);
            sampleConfigMap.put(key, new SampleInfo(destFile.getAbsolutePath(), displayName));

            saveConfigToPrefs();
            noteAdapter.notifyItemChanged(note);
            Toast.makeText(this, "Loaded Ch " + (channel + 1) + " Note " + note, Toast.LENGTH_SHORT).show();

        } catch (Exception e) {
            Toast.makeText(this, "Error loading WAV: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private String getFileNameFromUri(Uri uri) {
        String result = "sample.wav";
        try (Cursor cursor = getContentResolver().query(uri, null, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) result = cursor.getString(idx);
            }
        }
        return result;
    }

    private void saveConfigToPrefs() {
        SharedPreferences prefs = getSharedPreferences("OctapadPrefs", MODE_PRIVATE);
        prefs.edit().putString("samples_json", new Gson().toJson(sampleConfigMap)).apply();
    }

    private void loadSavedConfig() {
        SharedPreferences prefs = getSharedPreferences("OctapadPrefs", MODE_PRIVATE);
        String json = prefs.getString("samples_json", null);
        if (json != null) {
            Type type = new TypeToken<Map<String, SampleInfo>>() {}.getType();
            sampleConfigMap = new Gson().fromJson(json, type);
            for (Map.Entry<String, SampleInfo> entry : sampleConfigMap.entrySet()) {
                File f = new File(entry.getValue().filePath);
                if (f.exists()) {
                    int soundId = soundPool.load(f.getAbsolutePath(), 1);
                    soundIdMap.put(entry.getKey(), soundId);
                }
            }
        }
    }

    private class NoteAdapter extends RecyclerView.Adapter<NoteAdapter.ViewHolder> {
        private int highlightedNote = -1;

        public void highlightNote(int note) {
            int prev = highlightedNote;
            highlightedNote = note;
            if (prev != -1) notifyItemChanged(prev);
            notifyItemChanged(note);

            uiHandler.postDelayed(() -> {
                if (highlightedNote == note) {
                    highlightedNote = -1;
                    notifyItemChanged(note);
                }
            }, 150);
        }

        @NonNull
        @Override
        public ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View v = LayoutInflater.from(parent.getContext()).inflate(R.layout.item_note_slot, parent, false);
            return new ViewHolder(v);
        }

        @Override
        public void onBindViewHolder(@NonNull ViewHolder holder, int position) {
            String key = selectedChannel + "_" + position;
            SampleInfo info = sampleConfigMap.get(key);

            holder.txtNoteNumber.setText("Note " + position);
            if (info != null) {
                holder.txtFileName.setText(info.displayName);
                holder.txtFileName.setTextColor(Color.parseColor("#80CBC4"));
            } else {
                holder.txtFileName.setText("+ Add WAV");
                holder.txtFileName.setTextColor(Color.parseColor("#757575"));
            }

            if (position == highlightedNote) {
                holder.slotContainer.setBackgroundColor(Color.parseColor("#00C853"));
            } else if (info != null) {
                holder.slotContainer.setBackgroundColor(Color.parseColor("#2E3B3E"));
            } else {
                holder.slotContainer.setBackgroundColor(Color.parseColor("#212121"));
            }

            // Tap to Assign WAV File
            holder.itemView.setOnClickListener(v -> {
                pendingNoteToAssign = position;
                filePickerLauncher.launch(new String[]{"audio/x-wav", "audio/wav", "audio/*"});
            });

            // Long Press to Test Sound
            holder.itemView.setOnLongClickListener(v -> {
                triggerSound(selectedChannel, position, 127, "Screen Tap");
                return true;
            });
        }

        @Override
        public int getItemCount() {
            return 128; // MIDI Notes 0 to 127
        }

        class ViewHolder extends RecyclerView.ViewHolder {
            LinearLayout slotContainer;
            TextView txtNoteNumber, txtFileName;

            ViewHolder(View itemView) {
                super(itemView);
                slotContainer = itemView.findViewById(R.id.slotContainer);
                txtNoteNumber = itemView.findViewById(R.id.txtNoteNumber);
                txtFileName = itemView.findViewById(R.id.txtFileName);
            }
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        for (MidiOutputPort port : openPorts) {
            try { port.close(); } catch (Exception ignored) {}
        }
        if (soundPool != null) {
            soundPool.release();
        }
    }
}
