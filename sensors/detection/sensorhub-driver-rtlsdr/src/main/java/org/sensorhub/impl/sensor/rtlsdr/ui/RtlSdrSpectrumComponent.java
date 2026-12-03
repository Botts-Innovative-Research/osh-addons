/***************************** BEGIN LICENSE BLOCK ***************************
 The contents of this file are subject to the Mozilla Public License, v. 2.0.
 If a copy of the MPL was not distributed with this file, You can obtain one
 at http://mozilla.org/MPL/2.0/.

 Software distributed under the License is distributed on an "AS IS" basis,
 WITHOUT WARRANTY OF ANY KIND, either express or implied. See the License
 for the specific language governing rights and limitations under the License.

 Copyright (C) 2020-2026 Botts Innovative Research, Inc. All Rights Reserved.
 ******************************* END LICENSE BLOCK ***************************/
package org.sensorhub.impl.sensor.rtlsdr.ui;

import com.vaadin.annotations.JavaScript;
import com.vaadin.ui.AbstractJavaScriptComponent;
import com.vaadin.ui.UI;
import elemental.json.Json;
import elemental.json.JsonArray;
import org.sensorhub.impl.sensor.rtlsdr.RtlSdrConfig;
import org.sensorhub.impl.sensor.rtlsdr.RtlSdrDriver;
import org.sensorhub.impl.sensor.rtlsdr.dsp.RtlSdrAudioDemodulator;
import org.sensorhub.impl.sensor.rtlsdr.outputs.RtlSdrOutputSpectrum;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Timer;
import java.util.TimerTask;

@JavaScript({"rtlsdr_spectrum.js"})
public class RtlSdrSpectrumComponent extends AbstractJavaScriptComponent {
    private static final long serialVersionUID = 1L;
    private static final Logger log = LoggerFactory.getLogger(RtlSdrSpectrumComponent.class);

    private final RtlSdrDriver driver;
    private transient Timer pushTimer;
    private long lastFrameTimestamp = -1;

    private final transient RtlSdrAudioDemodulator.AudioFrameListener audioListener = (pcmData, numSamples, base64Pcm, channels) -> {
        try {
            UI ui = getUI();
            if (ui != null && isAttached()) {
                ui.access(() -> {
                    callFunction("playAudioChunk", base64Pcm, channels);
                    ui.push();
                });
            }
        } catch (Exception ignored) {
        }
    };

    public RtlSdrSpectrumComponent(RtlSdrDriver driver) {
        this.driver = driver;

        // Register client -> server callbacks
        addFunction("tuneFrequency", (JsonArray args) -> {
            try {
                if (args.length() > 0) {
                    double freqMhz = args.getNumber(0);
                    driver.setCenterFrequency(freqMhz);
                }
            } catch (Exception e) {
                log.error("Failed to tune frequency from UI: {}", e.getMessage());
            }
        });


        addFunction("setGain", (JsonArray args) -> {
            try {
                if (args.length() > 0) {
                    double gainDb = args.getNumber(0);
                    driver.setTunerGain(gainDb);
                    callFunction("updateTunerGainState", driver.getConfiguration().autoGain, driver.getConfiguration().tunerGain);
                }
            } catch (Exception e) {
                log.error("Failed to set gain from UI: {}", e.getMessage());
            }
        });

        addFunction("setAutoGain", (JsonArray args) -> {
            try {
                if (args.length() > 0) {
                    boolean autoGain = args.getBoolean(0);
                    driver.setAutoGain(autoGain);
                    callFunction("updateTunerGainState", driver.getConfiguration().autoGain, driver.getConfiguration().tunerGain);
                }
            } catch (Exception e) {
                log.error("Failed to set auto-gain from UI: {}", e.getMessage());
            }
        });

        addFunction("setAudioMode", (JsonArray args) -> {
            try {
                if (args.length() > 0) {
                    String modeStr = args.getString(0);
                    RtlSdrConfig.AudioDemodMode mode = RtlSdrConfig.AudioDemodMode.valueOf(modeStr.toUpperCase());
                    driver.setAudioMode(mode);
                }
            } catch (Exception e) {
                log.error("Failed to set audio mode from UI: {}", e.getMessage());
            }
        });

        addFunction("setAudioVolume", (JsonArray args) -> {
            try {
                if (args.length() > 0) {
                    double vol = args.getNumber(0);
                    driver.setAudioVolume((float) vol);
                }
            } catch (Exception e) {
                log.error("Failed to set audio volume from UI: {}", e.getMessage());
            }
        });

        addFunction("setSquelch", (JsonArray args) -> {
            try {
                if (args.length() > 0) {
                    double squelch = args.getNumber(0);
                    driver.setSquelchThreshold((float) squelch);
                }
            } catch (Exception e) {
                log.error("Failed to set squelch from UI: {}", e.getMessage());
            }
        });

        addFunction("toggleAudioRecording", (JsonArray args) -> {
            try {
                boolean enable = args.length() > 0 ? args.getBoolean(0) : !driver.isRecordingAudio();
                driver.setAudioRecording(enable);
                callFunction("updateRecordingState", driver.isRecordingAudio(), driver.getAudioRecorder().getCurrentFilePath());
            } catch (Exception e) {
                log.error("Failed to toggle audio recording from UI: {}", e.getMessage());
            }
        });

        addFunction("setOperatingMode", (JsonArray args) -> {
            try {
                if (args.length() > 0) {
                    String modeStr = args.getString(0);
                    RtlSdrConfig.OperatingMode mode = RtlSdrConfig.OperatingMode.valueOf(modeStr.toUpperCase());
                    driver.setOperatingMode(mode);
                    callFunction("updateOperatingModeState", driver.getConfiguration().operatingMode.name(),
                            driver.getConfiguration().sweepStartFrequency, driver.getConfiguration().sweepStopFrequency);
                }
            } catch (Throwable t) {
                log.error("Failed to set operating mode from UI: {}", t.getMessage(), t);
            }
        });

        addFunction("setSweepRange", (JsonArray args) -> {
            try {
                if (args.length() >= 2) {
                    double startMhz = args.getNumber(0);
                    double stopMhz = args.getNumber(1);
                    driver.setSweepRange(startMhz, stopMhz);
                    callFunction("updateOperatingModeState", driver.getConfiguration().operatingMode.name(),
                            driver.getConfiguration().sweepStartFrequency, driver.getConfiguration().sweepStopFrequency);
                }
            } catch (Exception e) {
                log.error("Failed to set sweep range from UI: {}", e.getMessage());
            }
        });

        addFunction("requestSpectrum", (JsonArray args) -> {
            pushLatestFrame();
        });
    }

    public void pushLatestFrame() {
        try {
            RtlSdrOutputSpectrum output = driver.getOutputSpectrum();
            if (output == null) {
                callFunction("setStatus", "WAITING", "Output spectrum not available");
                return;
            }

            RtlSdrOutputSpectrum.SpectrumFrame frame = output.getLatestSpectrumFrame();
            if (frame == null) {
                if (driver.isStarted()) {
                    callFunction("setStatus", "WAITING", "Tuned to " + driver.getEffectiveCenterFrequency() + " MHz. Awaiting samples...");
                } else {
                    callFunction("setStatus", "STOPPED", "Receiver stopped. Click Start above.");
                }
                return;
            }

            float[] powerDb = frame.powerDb;
            int len = powerDb.length;
            JsonArray jsonArray;

            if (len > 1200) {
                // Peak-pooling (max-decimation) for wideband sweep frames
                // Keeps 100% of RF carrier spikes and narrowband signals intact while reducing JSON payload by 90%
                int targetPoints = 1000;
                jsonArray = Json.createArray();
                for (int i = 0; i < targetPoints; i++) {
                    int startIdx = (int) ((long) i * len / targetPoints);
                    int endIdx = (int) ((long) (i + 1) * len / targetPoints);
                    float maxVal = -150.0f;
                    for (int j = startIdx; j < endIdx && j < len; j++) {
                        if (powerDb[j] > maxVal) {
                            maxVal = powerDb[j];
                        }
                    }
                    jsonArray.set(i, Math.round(maxVal * 10.0) / 10.0);
                }
            } else {
                jsonArray = Json.createArray();
                for (int i = 0; i < len; i++) {
                    jsonArray.set(i, Math.round(powerDb[i] * 10.0) / 10.0);
                }
            }

            callFunction("updateSpectrum", frame.centerFreqHz, frame.sampleRateHz, jsonArray);
        } catch (Exception e) {
            log.trace("Error in pushLatestFrame: {}", e.getMessage());
        }
    }

    private boolean lastRecordingState = false;
    private boolean lastAutoGainState = true;
    private double lastTunerGainState = 20.0;
    private String lastOpMode = "SPECTRUM_AUDIO";
    private double lastSweepStart = 88.0;
    private double lastSweepStop = 108.0;
    private int lastAudioVolume = -1;

    /**
     * Sends the complete receiver state (recording, gain, mode, volume, latest frame) to the
     * browser. Called on attach, and when the component becomes visible again (e.g. its tab
     * is re-selected), because the browser-side widget is rebuilt with HTML defaults.
     */
    public void pushFullState() {
        lastRecordingState = driver.isRecordingAudio();
        lastAutoGainState = driver.getConfiguration().autoGain;
        lastTunerGainState = driver.getConfiguration().tunerGain;
        lastOpMode = driver.getConfiguration().operatingMode != null ? driver.getConfiguration().operatingMode.name() : "SPECTRUM_AUDIO";
        lastSweepStart = driver.getConfiguration().sweepStartFrequency;
        lastSweepStop = driver.getConfiguration().sweepStopFrequency;
        lastAudioVolume = driver.getConfiguration().audioVolume;

        callFunction("updateRecordingState", lastRecordingState,
                driver.getAudioRecorder() != null ? driver.getAudioRecorder().getCurrentFilePath() : "");
        callFunction("updateTunerGainState", lastAutoGainState, lastTunerGainState);
        callFunction("updateOperatingModeState", lastOpMode, lastSweepStart, lastSweepStop);
        callFunction("updateAudioVolumeState", lastAudioVolume);
        pushLatestFrame();
    }

    @Override
    public void attach() {
        super.attach();

        // Register audio listener
        driver.getAudioDemodulator().addListener(audioListener);

        if (pushTimer != null) {
            pushTimer.cancel();
        }

        // Send initial state immediately
        pushFullState();

        // Start high-responsiveness 25 Hz refresh timer (every 40 ms)
        pushTimer = new Timer("RtlSdrSpectrumPush-" + driver.getLocalID(), true);
        pushTimer.scheduleAtFixedRate(new TimerTask() {
            @Override
            public void run() {
                try {
                    UI ui = getUI();
                    if (ui == null || !isAttached()) {
                        cancel();
                        return;
                    }

                    boolean currentRec = driver.isRecordingAudio();
                    boolean recStateChanged = (currentRec != lastRecordingState);
                    if (recStateChanged) {
                        lastRecordingState = currentRec;
                    }

                    boolean currentAutoGain = driver.getConfiguration().autoGain;
                    double currentTunerGain = driver.getConfiguration().tunerGain;
                    boolean gainStateChanged = (currentAutoGain != lastAutoGainState || Double.compare(currentTunerGain, lastTunerGainState) != 0);
                    if (gainStateChanged) {
                        lastAutoGainState = currentAutoGain;
                        lastTunerGainState = currentTunerGain;
                    }

                    String currentOpMode = driver.getConfiguration().operatingMode != null ? driver.getConfiguration().operatingMode.name() : "SPECTRUM_AUDIO";
                    double currentSweepStart = driver.getConfiguration().sweepStartFrequency;
                    double currentSweepStop = driver.getConfiguration().sweepStopFrequency;
                    boolean modeStateChanged = !currentOpMode.equals(lastOpMode)
                            || Double.compare(currentSweepStart, lastSweepStart) != 0
                            || Double.compare(currentSweepStop, lastSweepStop) != 0;
                    if (modeStateChanged) {
                        lastOpMode = currentOpMode;
                        lastSweepStart = currentSweepStart;
                        lastSweepStop = currentSweepStop;
                    }

                    // Keeps the slider in step with Apply Changes and ConSys/other clients
                    int currentVolume = driver.getConfiguration().audioVolume;
                    boolean volumeChanged = currentVolume != lastAudioVolume;
                    if (volumeChanged) {
                        lastAudioVolume = currentVolume;
                    }

                    RtlSdrOutputSpectrum output = driver.getOutputSpectrum();
                    RtlSdrOutputSpectrum.SpectrumFrame frame = (output != null) ? output.getLatestSpectrumFrame() : null;
                    boolean frameChanged = (frame != null && frame.timestamp != lastFrameTimestamp);

                    if (recStateChanged || gainStateChanged || modeStateChanged || volumeChanged || frameChanged) {
                        if (frame != null) {
                            lastFrameTimestamp = frame.timestamp;
                        }

                        ui.access(() -> {
                            if (recStateChanged) {
                                callFunction("updateRecordingState", currentRec,
                                        driver.getAudioRecorder() != null ? driver.getAudioRecorder().getCurrentFilePath() : "");
                            }
                            if (gainStateChanged) {
                                callFunction("updateTunerGainState", currentAutoGain, currentTunerGain);
                            }
                            if (modeStateChanged) {
                                callFunction("updateOperatingModeState", currentOpMode, currentSweepStart, currentSweepStop);
                            }
                            if (volumeChanged) {
                                callFunction("updateAudioVolumeState", currentVolume);
                            }
                            if (frameChanged) {
                                pushLatestFrame();
                            }
                            ui.push();
                        });
                    }

                } catch (Exception e) {
                    // ignore push error
                }
            }
        }, 300, 40);
    }

    @Override
    public void detach() {
        driver.getAudioDemodulator().removeListener(audioListener);
        if (pushTimer != null) {
            pushTimer.cancel();
            pushTimer = null;
        }
        super.detach();
    }
}
