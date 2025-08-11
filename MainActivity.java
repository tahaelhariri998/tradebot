package com.example.myapplication;

import android.os.Bundle;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.ImageProxy;
import androidx.camera.core.Preview;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.camera.view.PreviewView;
import androidx.constraintlayout.widget.ConstraintLayout;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.core.view.WindowCompat;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.CountDownTimer;
import android.os.Environment;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.Log;
import android.util.Size;
import android.view.View;
import android.widget.Button;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import com.github.mikephil.charting.charts.LineChart;
import com.github.mikephil.charting.components.XAxis;
import com.github.mikephil.charting.components.YAxis;
import com.github.mikephil.charting.data.Entry;
import com.github.mikephil.charting.data.LineData;
import com.github.mikephil.charting.data.LineDataSet;
import com.github.mikephil.charting.interfaces.datasets.ILineDataSet;
import com.google.android.material.switchmaterial.SwitchMaterial;
import com.google.common.util.concurrent.ListenableFuture;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Low Pass Filter (IIR) */
class LowPassFilter {
    private static final float ALPHA = 0.7f; // Reduced ALPHA for stronger filtering
    private float lastFilteredValue = 0f;
    private boolean isFirstValue = true;

    public float apply(float newValue) {
        if (isFirstValue) {
            lastFilteredValue = newValue;
            isFirstValue = false;
        } else {
            lastFilteredValue = ALPHA * newValue + (1.0f - ALPHA) * lastFilteredValue;
        }
        return lastFilteredValue;
    }
}

public class MainActivity extends AppCompatActivity {

    private enum RecordingMethod {
        FOUR_ZONES_FILTERED, // 4 large zones (out of 7) with LowPassFilter
        CENTER_BOX_RAW       // Center box without filters
    }
    private RecordingMethod currentRecordingMethod = RecordingMethod.FOUR_ZONES_FILTERED;

    private enum AppState {
        IDLE,
        WAITING_FOR_FINGER,
        STABILIZING,
        RECORDING,
        WAITING_FOR_INPUT
    }

    private AppState currentState = AppState.IDLE;

    private View colorView;
    private SeekBar hueSeekBar;
    private SeekBar brightnessSeekBar;
    private TextView brightnessValueText;
    private PreviewView previewView;
    private LineChart realtimeChart;
    private Button newRecordButton;
    private Button saveButton;
    private ConstraintLayout recordingLayout;
    private TextView instructionsTextView;
    private EditText bloodSugarEditText;
    private SwitchMaterial recordingMethodSwitch;

    private ListenableFuture<ProcessCameraProvider> cameraProviderFuture;
    private ExecutorService cameraExecutor;
    private LowPassFilter[] filters; // One filter per large zone
    private Toast statusToast = null;

    private CountDownTimer stabilizationTimer;
    private CountDownTimer recordingTimer;
    private List<Float> recordedPpgData;

    private static final int CAMERA_PERMISSION_REQUEST_CODE = 101;
    private static final int STORAGE_PERMISSION_REQUEST_CODE = 102;
    private static final String FOLDER_NAME = "PPG_Signals";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        setContentView(R.layout.activity_main);

        bindViews();
        recordedPpgData = new ArrayList<>();
        filters = new LowPassFilter[4]; // Initialize 4 filters for the large zones
        for (int i = 0; i < 4; i++) {
            filters[i] = new LowPassFilter();
        }

        setupListeners();
        checkSystemWritePermission();
        setupChart();
        cameraExecutor = Executors.newSingleThreadExecutor();
        checkCameraPermissionAndStartCamera();

        resetToIdleState();
    }

    private void bindViews() {
        colorView = findViewById(R.id.colorView);
        hueSeekBar = findViewById(R.id.hueSeekBar);
        brightnessSeekBar = findViewById(R.id.brightnessSeekBar);
        brightnessValueText = findViewById(R.id.brightnessValueText);
        previewView = findViewById(R.id.camera_preview);
        realtimeChart = findViewById(R.id.realtime_chart);
        newRecordButton = findViewById(R.id.newRecordButton);
        saveButton = findViewById(R.id.saveButton);
        recordingLayout = findViewById(R.id.recordingLayout);
        instructionsTextView = findViewById(R.id.instructionsTextView);
        bloodSugarEditText = findViewById(R.id.bloodSugarEditText);
        recordingMethodSwitch = findViewById(R.id.recordingMethodSwitch);
    }

    private void setupListeners() {
        hueSeekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                float currentHue = (float) progress;
                float[] hsv = {currentHue, 1.0f, 1.0f};
                colorView.setBackgroundColor(Color.HSVToColor(hsv));
            }
            @Override public void onStartTrackingTouch(SeekBar seekBar) {}
            @Override public void onStopTrackingTouch(SeekBar seekBar) {}
        });

        newRecordButton.setOnClickListener(v -> {
            currentState = AppState.WAITING_FOR_FINGER;
            updateUiForState();
            resetMeasurementProcess();
        });

        saveButton.setOnClickListener(v -> checkAndRequestStoragePermission());

        bloodSugarEditText.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                if (currentState == AppState.WAITING_FOR_INPUT) {
                    saveButton.setEnabled(s.length() > 0);
                }
            }
            @Override
            public void afterTextChanged(Editable s) {}
        });

        recordingMethodSwitch.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (isChecked) {
                currentRecordingMethod = RecordingMethod.CENTER_BOX_RAW;
                recordingMethodSwitch.setText("Recording Method: Center Box Raw");
                Toast.makeText(this, "Switched to: Center Box Raw", Toast.LENGTH_SHORT).show();
            } else {
                currentRecordingMethod = RecordingMethod.FOUR_ZONES_FILTERED;
                recordingMethodSwitch.setText("Recording Method: 4 Large Zones with LowPassFilter (7 Total)");
                Toast.makeText(this, "Switched to: 4 Large Zones with LowPassFilter (7 Total)", Toast.LENGTH_SHORT).show();
            }
        });
    }

    private void updateUiForState() {
        runOnUiThread(() -> {
            switch (currentState) {
                case IDLE:
                    newRecordButton.setVisibility(View.VISIBLE);
                    recordingMethodSwitch.setVisibility(View.VISIBLE);
                    recordingLayout.setVisibility(View.GONE);
                    break;
                case WAITING_FOR_FINGER:
                case STABILIZING:
                case RECORDING:
                    newRecordButton.setVisibility(View.GONE);
                    recordingMethodSwitch.setVisibility(View.GONE);
                    recordingLayout.setVisibility(View.VISIBLE);
                    bloodSugarEditText.setEnabled(false);
                    saveButton.setEnabled(false);
                    break;
                case WAITING_FOR_INPUT:
                    newRecordButton.setVisibility(View.GONE);
                    recordingMethodSwitch.setVisibility(View.GONE);
                    recordingLayout.setVisibility(View.VISIBLE);
                    bloodSugarEditText.setEnabled(true);
                    saveButton.setEnabled(bloodSugarEditText.getText().length() > 0);
                    break;
            }
        });
    }

    private void resetMeasurementProcess() {
        if (stabilizationTimer != null) stabilizationTimer.cancel();
        if (recordingTimer != null) recordingTimer.cancel();

        recordedPpgData.clear();
        if (realtimeChart.getData() != null) {
            realtimeChart.getData().clearValues();
            realtimeChart.notifyDataSetChanged();
            realtimeChart.invalidate();
        }

        // Reset filters for FOUR_ZONES_FILTERED
        if (currentRecordingMethod == RecordingMethod.FOUR_ZONES_FILTERED) {
            for (int i = 0; i < 4; i++) {
                filters[i] = new LowPassFilter();
            }
        }

        instructionsTextView.setText("Place your finger correctly on the camera");
        bloodSugarEditText.setText("");

        if (currentState != AppState.IDLE) {
            currentState = AppState.WAITING_FOR_FINGER;
        }
        updateUiForState();
    }

    private void resetToIdleState() {
        currentState = AppState.IDLE;
        resetMeasurementProcess();
        updateUiForState();
        instructionsTextView.setText("Press to start a new recording");
    }

    private void startStabilizationTimer() {
        currentState = AppState.STABILIZING;
        stabilizationTimer = new CountDownTimer(10000, 1000) {
            @Override
            public void onTick(long millisUntilFinished) {
                instructionsTextView.setText("Signal is good! Hold steady... " + (millisUntilFinished / 1000));
            }
            @Override
            public void onFinish() {
                startRecordingTimer();
            }
        }.start();
    }

    private void startRecordingTimer() {
        currentState = AppState.RECORDING;
        recordedPpgData.clear();

        recordingTimer = new CountDownTimer(30000, 1000) {
            @Override
            public void onTick(long millisUntilFinished) {
                instructionsTextView.setText("Recording... " + (millisUntilFinished / 1000));
            }
            @Override
            public void onFinish() {
                currentState = AppState.WAITING_FOR_INPUT;
                instructionsTextView.setText("Recording completed. Enter blood sugar value and press save.");
                updateUiForState();
                Toast.makeText(MainActivity.this, "30 seconds of data successfully recorded", Toast.LENGTH_SHORT).show();
            }
        }.start();
    }

    @SuppressLint("UnsafeOptInUsageError")
    void bindPreview(@NonNull ProcessCameraProvider cameraProvider) {
        cameraProvider.unbindAll();

        Preview preview = new Preview.Builder().build();
        preview.setSurfaceProvider(previewView.getSurfaceProvider());

        ImageAnalysis imageAnalysis = new ImageAnalysis.Builder()
                .setTargetResolution(new Size(120, 160))
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build();

        final float MIN_RED_AVG = 120f;
        final float MIN_LUMINANCE_AVG = 10f;

        imageAnalysis.setAnalyzer(cameraExecutor, image -> {
            ImageProxy.PlaneProxy yPlane = image.getPlanes()[0];
            ImageProxy.PlaneProxy vPlane = image.getPlanes()[2];
            float avgLuminance = calculateAverage(yPlane.getBuffer());
            float avgRed = calculateAverage(vPlane.getBuffer());

            boolean isFingerDetected = (avgRed > MIN_RED_AVG && avgLuminance > MIN_LUMINANCE_AVG);

            if (isFingerDetected) {
                if (currentRecordingMethod == RecordingMethod.CENTER_BOX_RAW) {
                    ByteBuffer buffer = vPlane.getBuffer();
                    int rowStride = vPlane.getRowStride();
                    int pixelStride = vPlane.getPixelStride();
                    int planeWidth = image.getWidth() / 2;
                    int planeHeight = image.getHeight() / 2;

                    int boxWidth = (int) (planeWidth * 0.40);
                    int boxHeight = (int) (planeHeight * 0.40);

                    int startX = (planeWidth - boxWidth) / 2;
                    int startY = (planeHeight - boxHeight) / 2;
                    int endX = startX + boxWidth;
                    int endY = startY + boxHeight;

                    long sum = 0;
                    int count = 0;

                    for (int y = startY; y < endY; y++) {
                        for (int x = startX; x < endX; x++) {
                            int pos = y * rowStride + x * pixelStride;
                            if (pos >= buffer.limit()) continue;
                            sum += buffer.get(pos) & 0xFF;
                            count++;
                        }
                    }

                    float average = (count > 0) ? (float) -sum / count : 0;
                    final float[] dataToSend = new float[]{average};

                    runOnUiThread(() -> handleSignalState(true, dataToSend));

                } else {
                    // Modified to 7 zones (4 large at ~20%, 3 small at ~7%), with stronger LowPassFilter
                    ByteBuffer buffer = vPlane.getBuffer();
                    int rowStride = vPlane.getRowStride();
                    int pixelStride = vPlane.getPixelStride();
                    int planeWidth = image.getWidth() / 2;
                    int planeHeight = image.getHeight() / 2;
                    int cropMarginX = (int) (planeWidth * 0.10);
                    int startX = cropMarginX;
                    int endX = planeWidth - cropMarginX;
                    int cropMarginY = (int) (planeHeight * 0.20);
                    int startY = cropMarginY;
                    int endY = planeHeight - cropMarginY;
                    int centralRegionHeight = endY - startY;

                    if (centralRegionHeight < 7) {
                        image.close();
                        return;
                    }

                    // Define proportions: 4 large zones (~20% each), 3 small zones (~7% each)
                    float[] proportions = {0.20f, 0.07f, 0.20f, 0.07f, 0.20f, 0.07f, 0.20f};
                    int[] sliceHeights = new int[7];
                    int totalHeight = 0;
                    for (int i = 0; i < 7; i++) {
                        sliceHeights[i] = (int) (centralRegionHeight * proportions[i]);
                        totalHeight += sliceHeights[i];
                    }

                    // Adjust the last slice to ensure total height matches centralRegionHeight
                    sliceHeights[6] += centralRegionHeight - totalHeight;

                    long[] sums = new long[7];
                    int[] counts = new int[7];
                    int currentY = startY;

                    // Calculate boundaries for each slice
                    int[] sliceStartY = new int[7];
                    int[] sliceEndY = new int[7];
                    for (int i = 0; i < 7; i++) {
                        sliceStartY[i] = currentY;
                        currentY += sliceHeights[i];
                        sliceEndY[i] = currentY;
                    }

                    // Process pixels
                    for (int y = startY; y < endY; y++) {
                        for (int x = startX; x < endX; x++) {
                            int sliceIndex = 6;
                            for (int i = 0; i < 7; i++) {
                                if (y >= sliceStartY[i] && y < sliceEndY[i]) {
                                    sliceIndex = i;
                                    break;
                                }
                            }
                            sliceIndex = Math.max(0, Math.min(6, sliceIndex));
                            int pos = y * rowStride + x * pixelStride;
                            if (pos >= buffer.limit()) continue;
                            int pixelValue = buffer.get(pos) & 0xFF;
                            sums[sliceIndex] += pixelValue;
                            counts[sliceIndex]++;
                        }
                    }

                    // Calculate averages for all 7 zones
                    final float[] averages = new float[7];
                    for (int i = 0; i < 7; i++) {
                        averages[i] = (counts[i] > 0) ? (float) -sums[i] / counts[i] : 0;
                    }

                    // Use only large zones (indices 0, 2, 4, 6) with stronger LowPassFilter
                    final float[] dataToSend = new float[4];
                    int[] largeZoneIndices = {0, 2, 4, 6};
                    for (int i = 0; i < 4; i++) {
                        dataToSend[i] = filters[i].apply(averages[largeZoneIndices[i]]);
                    }

                    runOnUiThread(() -> handleSignalState(true, dataToSend));
                }
            } else {
                runOnUiThread(() -> handleSignalState(false, null));
            }
            image.close();
        });

        CameraSelector cameraSelector = new CameraSelector.Builder()
                .requireLensFacing(CameraSelector.LENS_FACING_FRONT)
                .build();
        cameraProvider.bindToLifecycle(this, cameraSelector, preview, imageAnalysis);
    }

    private void handleSignalState(boolean isSignalGood, float[] data) {
        if (currentState == AppState.IDLE || currentState == AppState.WAITING_FOR_INPUT) {
            return;
        }

        if (isSignalGood) {
            realtimeChart.setVisibility(View.VISIBLE);
            if (statusToast != null) statusToast.cancel();

            for (float value : data) {
                addChartEntry(value);
            }

            if (currentState == AppState.WAITING_FOR_FINGER) {
                startStabilizationTimer();
            } else if (currentState == AppState.RECORDING) {
                for (float value : data) {
                    recordedPpgData.add(value);
                }
            }
        } else {
            realtimeChart.setVisibility(View.INVISIBLE);
            showStatusToast("Please adjust your finger position or fully cover the camera");

            if (currentState == AppState.STABILIZING || currentState == AppState.RECORDING) {
                Toast.makeText(this, "Signal lost! Process is restarting.", Toast.LENGTH_SHORT).show();
                resetMeasurementProcess();
            }
        }
    }

    private void showStatusToast(String message) {
        if (statusToast == null) {
            statusToast = Toast.makeText(MainActivity.this, message, Toast.LENGTH_SHORT);
        } else {
            statusToast.setText(message);
        }
        statusToast.show();
    }

    private void saveDataToCsv() {
        saveButton.setEnabled(false);

        String bloodSugarValue = bloodSugarEditText.getText().toString();
        if (bloodSugarValue.isEmpty()) {
            Toast.makeText(this, "Please enter the blood sugar value first!", Toast.LENGTH_SHORT).show();
            saveButton.setEnabled(true);
            return;
        }

        if (recordedPpgData.isEmpty()) {
            Toast.makeText(this, "No data to save!", Toast.LENGTH_SHORT).show();
            resetToIdleState();
            return;
        }

        StringBuilder fileContent = new StringBuilder();

        fileContent.append("recording_method\n");
        fileContent.append(currentRecordingMethod.name()).append("\n");

        fileContent.append("blood_sugar_value\n");
        fileContent.append(bloodSugarValue).append("\n");

        fileContent.append("ppg_data\n");
        for (Float dataPoint : recordedPpgData) {
            fileContent.append(dataPoint).append("\n");
        }

        try {
            File documentsFolder = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS);
            File appFolder = new File(documentsFolder, FOLDER_NAME);
            if (!appFolder.exists() && !appFolder.mkdirs()) {
                Log.e("SaveFile", "Folder could not be created!");
                Toast.makeText(this, "Folder creation failed", Toast.LENGTH_SHORT).show();
                runOnUiThread(() -> saveButton.setEnabled(true));
                return;
            }

            String timeStamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(new Date());
            String fileName = "PPG_Signal_" + timeStamp + ".csv";
            File file = new File(appFolder, fileName);

            FileWriter writer = new FileWriter(file);
            writer.write(fileContent.toString());
            writer.flush();
            writer.close();

            Toast.makeText(this, "Successfully saved: " + file.getAbsolutePath(), Toast.LENGTH_LONG).show();
            Log.d("SaveFile", "File successfully saved: " + file.getAbsolutePath());

            resetToIdleState();

        } catch (IOException e) {
            Log.e("SaveFile", "Error occurred while saving the file", e);
            Toast.makeText(this, "File could not be saved: " + e.getMessage(), Toast.LENGTH_LONG).show();
            if (currentState != AppState.IDLE) {
                runOnUiThread(() -> saveButton.setEnabled(true));
            }
        }
    }

    private void setupChart() {
        realtimeChart.getDescription().setEnabled(false);
        realtimeChart.setTouchEnabled(true);
        realtimeChart.setDragEnabled(true);
        realtimeChart.setScaleEnabled(true);
        realtimeChart.setDrawGridBackground(false);
        realtimeChart.setPinchZoom(true);
        realtimeChart.setBackgroundColor(Color.TRANSPARENT);
        realtimeChart.setVisibility(View.INVISIBLE);

        LineData data = new LineData();
        data.setValueTextColor(Color.WHITE);
        realtimeChart.setData(data);

        XAxis xl = realtimeChart.getXAxis();
        xl.setTextColor(Color.DKGRAY);
        xl.setDrawGridLines(false);
        xl.setAvoidFirstLastClipping(true);
        xl.setEnabled(true);
        xl.setPosition(XAxis.XAxisPosition.BOTTOM);

        YAxis leftAxis = realtimeChart.getAxisLeft();
        leftAxis.setTextColor(Color.DKGRAY);
        leftAxis.setDrawGridLines(true);

        realtimeChart.getAxisRight().setEnabled(false);
        realtimeChart.getLegend().setEnabled(false);
    }

    private void addChartEntry(float value) {
        LineData data = realtimeChart.getData();
        if (data == null) return;

        ILineDataSet set = data.getDataSetByIndex(0);
        if (set == null) {
            set = createSet();
            data.addDataSet(set);
        }

        data.addEntry(new Entry(set.getEntryCount(), value), 0);
        data.notifyDataChanged();
        realtimeChart.notifyDataSetChanged();

        final int lookbackCount = 200;
        int entryCount = set.getEntryCount();

        if (entryCount < 2) {
            realtimeChart.moveViewToX(data.getEntryCount());
            return;
        }

        int startIndex = Math.max(0, entryCount - lookbackCount);
        float minY = Float.MAX_VALUE;
        float maxY = -Float.MAX_VALUE;

        for (int i = startIndex; i < entryCount; i++) {
            Entry entry = set.getEntryForIndex(i);
            if (entry != null) {
                if (entry.getY() < minY) minY = entry.getY();
                if (entry.getY() > maxY) maxY = entry.getY();
            }
        }

        float range = maxY - minY;
        if (range < 0.1f) range = 0.1f;
        float padding = range * 0.20f;

        YAxis leftAxis = realtimeChart.getAxisLeft();
        leftAxis.setAxisMinimum(minY - padding);
        leftAxis.setAxisMaximum(maxY + padding);

        realtimeChart.setVisibleXRangeMaximum(200);
        realtimeChart.moveViewToX(data.getEntryCount());
    }

    private LineDataSet createSet() {
        LineDataSet set = new LineDataSet(null, "PPG Signal");
        set.setAxisDependency(YAxis.AxisDependency.LEFT);
        set.setColor(Color.RED);
        set.setLineWidth(2f);
        set.setDrawCircles(false);
        set.setDrawValues(false);
        set.setMode(LineDataSet.Mode.CUBIC_BEZIER);
        return set;
    }

    private float calculateAverage(ByteBuffer buffer) {
        long sum = 0;
        int count = 0;
        buffer.rewind();
        while (buffer.hasRemaining()) {
            sum += buffer.get() & 0xFF;
            count++;
        }
        return (count > 0) ? (float) sum / count : 0;
    }

    private void checkCameraPermissionAndStartCamera() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera();
        } else {
            ActivityCompat.requestPermissions(this, new String[]{Manifest.permission.CAMERA}, CAMERA_PERMISSION_REQUEST_CODE);
        }
    }

    private void startCamera() {
        cameraProviderFuture = ProcessCameraProvider.getInstance(this);
        cameraProviderFuture.addListener(() -> {
            try {
                ProcessCameraProvider cameraProvider = cameraProviderFuture.get();
                bindPreview(cameraProvider);
            } catch (ExecutionException | InterruptedException e) {
                Log.e("CameraX", "Camera could not be started.", e);
                Toast.makeText(this, "Camera could not be started", Toast.LENGTH_SHORT).show();
            }
        }, ContextCompat.getMainExecutor(this));
    }

    private void checkSystemWritePermission() {
        boolean permissionGranted = (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) || Settings.System.canWrite(this);
        if (permissionGranted) {
            setupBrightnessSlider();
        } else {
            showPermissionDialog();
        }
    }

    private void showPermissionDialog() {
        new AlertDialog.Builder(this)
                .setTitle("Permission Required")
                .setMessage("This app requires permission to modify system settings to control screen brightness.")
                .setPositiveButton("Go to Settings", (dialog, which) -> {
                    Intent intent = new Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS);
                    intent.setData(Uri.parse("package:" + getPackageName()));
                    startActivity(intent);
                })
                .setNegativeButton("Cancel", (dialog, which) -> {
                    Toast.makeText(this, "Screen brightness cannot be controlled without this permission.", Toast.LENGTH_LONG).show();
                    brightnessSeekBar.setEnabled(false);
                    brightnessValueText.setText("Not Available");
                })
                .setCancelable(false)
                .show();
    }

    private void setupBrightnessSlider() {
        brightnessSeekBar.setEnabled(true);
        brightnessSeekBar.setMax(255);
        try {
            int currentSystemBrightness = Settings.System.getInt(getContentResolver(), Settings.System.SCREEN_BRIGHTNESS);
            brightnessSeekBar.setProgress(currentSystemBrightness);
            updateBrightnessText(currentSystemBrightness);
        } catch (Settings.SettingNotFoundException e) {
            e.printStackTrace();
        }

        brightnessSeekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (fromUser) {
                    Settings.System.putInt(getContentResolver(), Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL);
                    Settings.System.putInt(getContentResolver(), Settings.System.SCREEN_BRIGHTNESS, progress);
                    updateBrightnessText(progress);
                }
            }
            @Override public void onStartTrackingTouch(SeekBar seekBar) {}
            @Override public void onStopTrackingTouch(SeekBar seekBar) {}
        });
    }

    private void updateBrightnessText(int brightnessValue) {
        int percentage = (int) ((brightnessValue / 255.0) * 100);
        brightnessValueText.setText(percentage + "%");
    }

    private void checkAndRequestStoragePermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (!Environment.isExternalStorageManager()) {
                try {
                    Intent intent = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                    intent.addCategory("android.intent.category.DEFAULT");
                    intent.setData(Uri.parse(String.format("package:%s", getApplicationContext().getPackageName())));
                    startActivityForResult(intent, STORAGE_PERMISSION_REQUEST_CODE);
                } catch (Exception e) {
                    Intent intent = new Intent();
                    intent.setAction(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION);
                    startActivityForResult(intent, STORAGE_PERMISSION_REQUEST_CODE);
                }
            } else {
                saveDataToCsv();
            }
        } else {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this,
                        new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE},
                        STORAGE_PERMISSION_REQUEST_CODE);
            } else {
                saveDataToCsv();
            }
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        switch (requestCode) {
            case CAMERA_PERMISSION_REQUEST_CODE:
                if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                    startCamera();
                } else {
                    Toast.makeText(this, "Camera permission is required.", Toast.LENGTH_LONG).show();
                }
                break;
            case STORAGE_PERMISSION_REQUEST_CODE:
                if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                    Toast.makeText(this, "Storage permission granted.", Toast.LENGTH_SHORT).show();
                    saveDataToCsv();
                } else {
                    Toast.makeText(this, "Storage permission is required to save the file.", Toast.LENGTH_LONG).show();
                }
                break;
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, @Nullable Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == STORAGE_PERMISSION_REQUEST_CODE) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                if (Environment.isExternalStorageManager()) {
                    Toast.makeText(this, "File access permission granted.", Toast.LENGTH_SHORT).show();
                    saveDataToCsv();
                } else {
                    Toast.makeText(this, "File access permission is required to save.", Toast.LENGTH_LONG).show();
                }
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        checkSystemWritePermission();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        cameraExecutor.shutdown();
        if (stabilizationTimer != null) stabilizationTimer.cancel();
        if (recordingTimer != null) recordingTimer.cancel();
    }
}
