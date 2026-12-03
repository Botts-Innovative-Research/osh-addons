/***************************** BEGIN LICENSE BLOCK ***************************
 The contents of this file are subject to the Mozilla Public License, v. 2.0.
 If a copy of the MPL was not distributed with this file, You can obtain one
 at http://mozilla.org/MPL/2.0/.

 Software distributed under the License is distributed on an "AS IS" basis,
 WITHOUT WARRANTY OF ANY KIND, either express or implied. See the License
 for the specific language governing rights and limitations under the License.

 Copyright (C) 2020-2026 Botts Innovative Research, Inc. All Rights Reserved.
 ******************************* END LICENSE BLOCK ***************************/
package org.sensorhub.impl.sensor.rtlsdr;

import org.sensorhub.api.command.CommandException;
import org.sensorhub.api.common.SensorHubException;
import org.sensorhub.api.module.ModuleEvent;
import org.sensorhub.impl.sensor.AbstractSensorModule;
import org.sensorhub.impl.sensor.rtlsdr.controls.RtlSdrControlReceiver;
import org.sensorhub.impl.sensor.rtlsdr.dsp.RtlSdrAudioDemodulator;
import org.sensorhub.impl.sensor.rtlsdr.dsp.RtlSdrAudioRecorder;
import org.sensorhub.impl.sensor.rtlsdr.dsp.RtlSdrSweepEngine;
import org.sensorhub.impl.sensor.rtlsdr.lib.RtlSdrDevice;
import org.sensorhub.impl.sensor.rtlsdr.outputs.RtlSdrOutputAdsb;
import org.sensorhub.impl.sensor.rtlsdr.outputs.RtlSdrOutputAis;
import org.sensorhub.impl.sensor.rtlsdr.outputs.RtlSdrOutputAudio;
import org.sensorhub.impl.sensor.rtlsdr.outputs.RtlSdrOutputSettings;
import org.sensorhub.impl.sensor.rtlsdr.outputs.RtlSdrOutputSpectrum;
import org.vast.ogc.om.MovingFeature;
import org.vast.sensorML.SMLFactory;
import org.vast.sensorML.SMLHelper;
import org.vast.swe.SWEHelper;
import net.opengis.sensorml.v20.ClassifierList;
import net.opengis.sensorml.v20.IdentifierList;
import net.opengis.sensorml.v20.Term;

import java.io.IOException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Driver implementation for the RTL-SDR software-defined radio receiver.
 * Controls a single RTL2832-based USB dongle via JNA bindings to librtlsdr.
 * Supports Spectrum & Audio monitoring, 1090 MHz ADS-B, and Marine AIS modes.
 */
public class RtlSdrDriver extends AbstractSensorModule<RtlSdrConfig> {
    static final String UID_PREFIX = "urn:osh:sensor:rtlsdr:";
    static final String XML_PREFIX = "rtlSdr";

    // Fixed tuning used by the decoder modes (the user's center frequency / sample rate are kept for SPECTRUM_AUDIO)
    static final double ADSB_FREQ_MHZ = 1090.0;
    static final int ADSB_SAMPLE_RATE = 2_000_000;
    static final double AIS_FREQ_MHZ = 162.0;
    // AIS channels are only +-25 kHz from 162.0 MHz: a narrow rate lets the dongle's own decimation
    // filter reject strong nearby signals (NOAA weather radio at 162.40-162.55 MHz) and cuts CPU ~7x
    static final int AIS_SAMPLE_RATE = 288_000;

    private RtlSdrDevice device;
    private RtlSdrControlReceiver controlReceiver;
    private RtlSdrOutputSettings outputSettings;
    private RtlSdrOutputSpectrum outputSpectrum;
    private RtlSdrOutputAudio outputAudio;
    private RtlSdrOutputAdsb outputAdsb;
    private RtlSdrOutputAis outputAis;
    private final RtlSdrAudioDemodulator audioDemodulator = new RtlSdrAudioDemodulator();
    private final RtlSdrAudioRecorder audioRecorder = new RtlSdrAudioRecorder();
    private final RtlSdrSweepEngine sweepEngine = new RtlSdrSweepEngine(this);
    private ScheduledExecutorService keepAliveExecutor;

    @Override
    public void doInit() throws SensorHubException {
        super.doInit();

        if (config.operatingMode == null) {
            config.operatingMode = RtlSdrConfig.OperatingMode.SPECTRUM_AUDIO;
        }
        if (config.audioMode == null) {
            config.audioMode = RtlSdrConfig.AudioDemodMode.OFF;
        }

        generateUniqueID(UID_PREFIX, config.serialNumber);
        generateXmlID(XML_PREFIX, config.serialNumber);

        // Controls
        controlReceiver = new RtlSdrControlReceiver(this);
        addControlInput(controlReceiver);
        controlReceiver.doInit();

        // Outputs
        outputSettings = new RtlSdrOutputSettings(this);
        addOutput(outputSettings, false);
        outputSettings.doInit();

        outputSpectrum = new RtlSdrOutputSpectrum(this);
        addOutput(outputSpectrum, false);
        outputSpectrum.doInit();

        outputAdsb = new RtlSdrOutputAdsb(this);
        addOutput(outputAdsb, false);
        outputAdsb.doInit();
        if (config != null && outputAdsb.getDecoder() != null) {
            outputAdsb.getDecoder().setReceiverLocation(config.receiverLat, config.receiverLon);
        }

        outputAis = new RtlSdrOutputAis(this);
        addOutput(outputAis, false);
        outputAis.doInit();

        outputAudio = new RtlSdrOutputAudio(this);
        addOutput(outputAudio, false);
        outputAudio.doInit();

        // Wire audio listeners (streaming output & on-demand recorder)
        audioDemodulator.addListener(outputAudio);
        audioDemodulator.addListener(audioRecorder);
        audioRecorder.setStatusListener((isRec, path, dur) -> publishCurrentSettings());
    }

    @Override
    public synchronized void updateConfig(RtlSdrConfig newConfig) throws SensorHubException {
        // Changes to identity or output structure need a full stop -> re-init -> start
        boolean needsReinit = !java.util.Objects.equals(newConfig.serialNumber, config.serialNumber)
                || newConfig.deviceIndex != config.deviceIndex;

        if (!needsReinit && isStarted() && device != null && device.isOpen()) {
            // Apply tuning/audio changes in place on the open device
            RtlSdrConfig.OperatingMode prevMode = getOperatingMode();
            this.config = newConfig;
            RtlSdrConfig.OperatingMode newMode = getOperatingMode();
            try {
                if (prevMode == RtlSdrConfig.OperatingMode.SWEEP_SURVEY && newMode != prevMode) {
                    stopSweep();
                }
                configureDevice();
                audioDemodulator.setMode(config.audioMode);
                audioDemodulator.setVolume(config.audioVolume / 100.0f);
                audioDemodulator.setSquelchThresholdDb((float) config.squelchThreshold);
                audioDemodulator.setCwBfoPitchHz((float) config.cwBfoToneHz);
                if (newMode == RtlSdrConfig.OperatingMode.SWEEP_SURVEY) {
                    sweepEngine.start(); // no-op if already running
                }
                publishCurrentSettings();
            } catch (IOException e) {
                throw new SensorHubException("Failed to reconfigure RTL-SDR: " + e.getMessage(), e);
            }
            if (eventHandler != null) {
                eventHandler.publish(new ModuleEvent(this, ModuleEvent.Type.CONFIG_CHANGED));
            }
            return;
        }

        super.updateConfig(newConfig);
    }

    /**
     * @return the active operating mode, never null
     */
    public RtlSdrConfig.OperatingMode getOperatingMode() {
        return config.operatingMode != null ? config.operatingMode : RtlSdrConfig.OperatingMode.SPECTRUM_AUDIO;
    }

    /**
     * @return true if the current mode uses a fixed frequency and sample rate (ADS-B, AIS)
     */
    public boolean isFixedTuningMode() {
        RtlSdrConfig.OperatingMode mode = getOperatingMode();
        return mode == RtlSdrConfig.OperatingMode.ADSB_RECEIVER || mode == RtlSdrConfig.OperatingMode.AIS_RECEIVER;
    }

    /**
     * @return the center frequency (MHz) the tuner uses in the current mode
     */
    public double getEffectiveCenterFrequency() {
        switch (getOperatingMode()) {
            case ADSB_RECEIVER: return ADSB_FREQ_MHZ;
            case AIS_RECEIVER: return AIS_FREQ_MHZ;
            default: return config.centerFrequency;
        }
    }

    /**
     * @return the sample rate (Hz) the tuner uses in the current mode
     */
    public int getEffectiveSampleRate() {
        switch (getOperatingMode()) {
            case ADSB_RECEIVER: return ADSB_SAMPLE_RATE;
            case AIS_RECEIVER: return AIS_SAMPLE_RATE;
            default: return config.sampleRate;
        }
    }

    private void configureDevice() throws IOException {
        // Mode presets are derived, not written into config, so the user's own
        // center frequency and sample rate survive a trip through ADS-B/AIS mode
        if (outputAdsb != null && outputAdsb.getDecoder() != null) {
            outputAdsb.getDecoder().setReceiverLocation(config.receiverLat, config.receiverLon);
        }

        // Configure sample rate first
        device.setSampleRate(getEffectiveSampleRate());

        // Configure center frequency (and direct sampling mode)
        applyFrequency(getEffectiveCenterFrequency());

        // Configure gain
        if (config.autoGain) {
            device.setTunerGainMode(false);
        } else {
            device.setTunerGainMode(true);
            int gainTenths = (int) Math.round(config.tunerGain * 10.0);
            device.setTunerGain(gainTenths);
        }

        // Configure AGC, PPM (librtlsdr rejects setting the value it already has)
        device.setAgcMode(config.agcMode);
        if (device.getFreqCorrection() != config.ppmCorrection) {
            device.setFreqCorrection(config.ppmCorrection);
        }
    }

    /**
     * Tunes the device, engaging direct sampling below 24 MHz where R820T-type tuners cannot tune.
     */
    private void applyFrequency(double freqMHz) throws IOException {
        if (freqMHz < 24.0 && config.directSampling == 0) {
            device.setDirectSampling(2); // Q-branch
        } else {
            device.setDirectSampling(config.directSampling);
        }
        device.setCenterFreq(Math.round(freqMHz * 1_000_000.0));
    }

    private void stopSweep() {
        if (sweepEngine.isRunning()) {
            sweepEngine.stop();
        }
        if (outputSpectrum != null) {
            outputSpectrum.resetFrame();
        }
    }

    @Override
    public void doStart() throws SensorHubException {
        super.doStart();

        try {
            int targetIndex = config.deviceIndex;
            if (config.serialNumber != null && !config.serialNumber.isBlank()) {
                int indexBySerial = RtlSdrDevice.getIndexBySerial(config.serialNumber.trim());
                if (indexBySerial >= 0) {
                    targetIndex = indexBySerial;
                    getLogger().info("Matched RTL-SDR serial number '{}' to device index {}", config.serialNumber, targetIndex);
                }
            }

            if (device == null || !device.isOpen() || device.getCurrentDeviceIndex() != targetIndex) {
                if (device != null) {
                    try {
                        device.close();
                    } catch (Throwable t) {
                        getLogger().warn("Error closing existing RTL-SDR device: {}", t.getMessage());
                    } finally {
                        device = null;
                    }
                }
                device = new RtlSdrDevice();
                getLogger().info("Opening RTL-SDR device index: {}", targetIndex);
                device.open(targetIndex);
            } else {
                getLogger().info("Reusing open RTL-SDR device handle (index: {})", device.getCurrentDeviceIndex());
            }

            configureDevice();

            // Configure audio demodulator
            audioDemodulator.setMode(config.audioMode);
            audioDemodulator.setVolume(config.audioVolume / 100.0f);
            audioDemodulator.setSquelchThresholdDb((float) config.squelchThreshold);
            audioDemodulator.setCwBfoPitchHz((float) config.cwBfoToneHz);

            // Start ADS-B / AIS dispatch workers (stopped again in doStop)
            outputAdsb.startDispatch();
            outputAis.startDispatch();

            // Set up sample listener dispatching according to active OperatingMode
            registerSampleListeners();

            // Always start continuous async streaming
            device.startStreaming();

            // Start processing according to mode
            if (config.operatingMode == RtlSdrConfig.OperatingMode.SWEEP_SURVEY) {
                sweepEngine.start();
            }

            // Publish initial settings
            publishCurrentSettings();

            // Schedule periodic settings heartbeat (every 30 seconds) to prevent WebSocket idle timeout
            stopKeepAliveExecutor();
            keepAliveExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "RtlSdr-Heartbeat");
                t.setDaemon(true);
                return t;
            });
            keepAliveExecutor.scheduleAtFixedRate(this::publishCurrentSettings, 30, 30, TimeUnit.SECONDS);

        } catch (Throwable t) {
            getLogger().error("Failed to start RTL-SDR device", t);
            stopDispatchWorkers();
            if (device != null) {
                try {
                    device.close();
                } catch (Throwable ignored) {
                } finally {
                    device = null;
                }
            }
            throw new SensorHubException("Failed to start RTL-SDR device: " + t.getMessage(), t);
        }
    }

    @Override
    public void doStop() throws SensorHubException {
        // Must be null-safe (also runs after a failed doStart) and must never throw,
        // otherwise the module is left wedged in STOPPING.
        stopKeepAliveExecutor();
        try {
            sweepEngine.stop();
        } catch (Throwable t) {
            getLogger().warn("Error stopping sweep engine: {}", t.getMessage());
        }
        try {
            if (audioRecorder.isRecording()) {
                audioRecorder.stopRecording();
            }
        } catch (Throwable t) {
            getLogger().warn("Error stopping audio recording: {}", t.getMessage());
        }
        stopDispatchWorkers();

        // Release the USB device so it is not left claimed while the module is stopped
        // or when the hub shuts down (cleanup() only runs on module deletion).
        if (device != null) {
            try {
                if (device.isOpen()) {
                    device.stopStreaming();
                }
                device.close();
            } catch (Throwable t) {
                getLogger().warn("Error closing RTL-SDR device: {}", t.getMessage());
            } finally {
                device = null;
            }
        }

        publishCurrentSettings();
        super.doStop();
    }

    private void stopDispatchWorkers() {
        if (outputAdsb != null) {
            outputAdsb.stopDispatch();
        }
        if (outputAis != null) {
            outputAis.stopDispatch();
        }
    }

    private void stopKeepAliveExecutor() {
        if (keepAliveExecutor != null) {
            try {
                keepAliveExecutor.shutdownNow();
            } catch (Throwable ignored) {
            } finally {
                keepAliveExecutor = null;
            }
        }
    }

    @Override
    public void cleanup() {
        stopKeepAliveExecutor();
        stopDispatchWorkers();
        if (device != null) {
            try {
                device.close();
            } catch (Throwable ignored) {
            } finally {
                device = null;
            }
        }
        try {
            super.cleanup();
        } catch (SensorHubException e) {
            getLogger().warn("Error in super.cleanup(): {}", e.getMessage());
        }
    }

    @Override
    public boolean isConnected() {
        return device != null && device.isOpen();
    }

    public synchronized void setCenterFrequency(double freqMHz) throws CommandException {
        config.centerFrequency = freqMHz;
        if (isFixedTuningMode()) {
            // Remembered for SPECTRUM_AUDIO; retuning now would break the ADS-B/AIS decoder
            getLogger().info("Center frequency {} MHz stored; not applied while in {} mode", freqMHz, getOperatingMode());
        } else if (device != null && device.isOpen()) {
            try {
                applyFrequency(freqMHz);
            } catch (IOException e) {
                throw new CommandException("Failed to set center frequency: " + e.getMessage(), e);
            }
        }
        publishCurrentSettings();
    }

    public synchronized void setTunerGain(double gainDb) throws CommandException {
        config.tunerGain = gainDb;
        config.autoGain = false;
        if (device != null && device.isOpen()) {
            try {
                int gainTenths = (int) Math.round(gainDb * 10.0);
                device.setTunerGain(gainTenths);
            } catch (IOException e) {
                throw new CommandException("Failed to set tuner gain: " + e.getMessage(), e);
            }
        }
        publishCurrentSettings();
    }

    public synchronized void setAutoGain(boolean autoGain) throws CommandException {
        config.autoGain = autoGain;
        if (device != null && device.isOpen()) {
            try {
                device.setTunerGainMode(!autoGain);
            } catch (IOException e) {
                throw new CommandException("Failed to set auto gain mode: " + e.getMessage(), e);
            }
        }
        publishCurrentSettings();
    }

    public synchronized void setSampleRate(int rateHz) throws CommandException {
        config.sampleRate = rateHz;
        if (isFixedTuningMode()) {
            getLogger().info("Sample rate {} Hz stored; not applied while in {} mode", rateHz, getOperatingMode());
        } else if (device != null && device.isOpen()) {
            try {
                device.setSampleRate(rateHz);
            } catch (IOException e) {
                throw new CommandException("Failed to set sample rate: " + e.getMessage(), e);
            }
        }
        publishCurrentSettings();
    }

    public synchronized void setAgcMode(boolean agcMode) throws CommandException {
        config.agcMode = agcMode;
        if (device != null && device.isOpen()) {
            try {
                device.setAgcMode(agcMode);
            } catch (IOException e) {
                throw new CommandException("Failed to set AGC mode: " + e.getMessage(), e);
            }
        }
        publishCurrentSettings();
    }

    public RtlSdrAudioDemodulator getAudioDemodulator() {
        return audioDemodulator;
    }

    private void registerSampleListeners() {
        if (device == null) return;
        device.clearSampleListeners();
        device.addSampleListener((buffer, len) -> {
            long freqHz = Math.round(getEffectiveCenterFrequency() * 1_000_000.0);
            int rate = getEffectiveSampleRate();
            switch (getOperatingMode()) {
                case SWEEP_SURVEY:
                    if (sweepEngine.isRunning()) {
                        sweepEngine.onSamples(buffer, len);
                    }
                    break;
                case ADSB_RECEIVER:
                    if (outputAdsb != null) {
                        outputAdsb.processSamples(buffer, len, rate);
                    }
                    if (outputSpectrum != null) {
                        outputSpectrum.processSamples(buffer, len, freqHz, rate);
                    }
                    break;
                case AIS_RECEIVER:
                    if (outputAis != null) {
                        outputAis.processSamples(buffer, len, rate);
                    }
                    if (outputSpectrum != null) {
                        outputSpectrum.processSamples(buffer, len, freqHz, rate);
                    }
                    break;
                case SPECTRUM_AUDIO:
                default:
                    if (outputSpectrum != null) {
                        outputSpectrum.processSamples(buffer, len, freqHz, rate);
                    }
                    audioDemodulator.processSamples(buffer, len, rate);
                    break;
            }
        });
    }

    public synchronized void setOperatingMode(RtlSdrConfig.OperatingMode mode) {
        RtlSdrConfig.OperatingMode prevMode = getOperatingMode();
        config.operatingMode = mode;
        if (mode != prevMode && device != null && device.isOpen() && isStarted()) {
            try {
                if (prevMode == RtlSdrConfig.OperatingMode.SWEEP_SURVEY) {
                    stopSweep();
                }
                if (mode == RtlSdrConfig.OperatingMode.SWEEP_SURVEY) {
                    sweepEngine.start();
                } else {
                    // Clear the old frame so the UI switches immediately, then retune for the new mode
                    if (outputSpectrum != null) {
                        outputSpectrum.resetFrame();
                    }
                    if (mode == RtlSdrConfig.OperatingMode.ADSB_RECEIVER && outputAdsb != null && outputAdsb.getDecoder() != null) {
                        outputAdsb.getDecoder().setReceiverLocation(config.receiverLat, config.receiverLon);
                    }
                    device.setSampleRate(getEffectiveSampleRate());
                    applyFrequency(getEffectiveCenterFrequency());
                }
            } catch (Throwable t) {
                getLogger().error("Error switching operating mode to {}: {}", mode, t.getMessage(), t);
            }
        }
        publishCurrentSettings();
    }

    public synchronized void setSweepRange(double startMhz, double stopMhz) {
        if (stopMhz <= startMhz) {
            stopMhz = startMhz + 20.0;
        }
        double span = stopMhz - startMhz;
        span = Math.max(2.0, Math.min(20.0, span));
        int spanMul2 = (int) Math.round(span / 2.0);
        if (spanMul2 < 1) spanMul2 = 1;
        if (spanMul2 > 10) spanMul2 = 10;
        config.sweepStartFrequency = startMhz;
        config.sweepStopFrequency = startMhz + (spanMul2 * 2.0);
        publishCurrentSettings();
    }

    public RtlSdrSweepEngine getSweepEngine() {
        return sweepEngine;
    }

    public synchronized void setAudioMode(RtlSdrConfig.AudioDemodMode mode) {
        config.audioMode = mode;
        audioDemodulator.setMode(mode);
    }

    public synchronized void setAudioVolume(float vol) {
        config.audioVolume = Math.round(vol * 100.0f);
        audioDemodulator.setVolume(vol);
    }

    public synchronized void setSquelchThreshold(float squelchDb) {
        config.squelchThreshold = squelchDb;
        audioDemodulator.setSquelchThresholdDb(squelchDb);
    }

    public RtlSdrOutputSpectrum getOutputSpectrum() {
        return outputSpectrum;
    }

    public RtlSdrOutputSettings getOutputSettings() {
        return outputSettings;
    }

    public RtlSdrOutputAdsb getOutputAdsb() {
        return outputAdsb;
    }

    public RtlSdrOutputAis getOutputAis() {
        return outputAis;
    }

    public RtlSdrOutputAudio getOutputAudio() {
        return outputAudio;
    }

    public String addOrUpdateAircraftFoi(String icao, String callsign) {
        String foiUID = UID_PREFIX + "aircraft:" + icao;
        synchronized (foiMap) {
            if (!foiMap.containsKey(foiUID)) {
                MovingFeature foi = new MovingFeature();
                foi.setId(icao);
                foi.setUniqueIdentifier(foiUID);
                foi.setDescription("ADS-B Aircraft " + icao);
                if (callsign != null && !callsign.isEmpty()) {
                    foi.setName(callsign);
                } else {
                    foi.setName(icao);
                }
                addFoi(foi);
                getLogger().info("Registered new aircraft FOI: {}", foiUID);
            }
        }
        return foiUID;
    }

    public String addOrUpdateVesselFoi(long mmsi, String vesselName) {
        String foiUID = UID_PREFIX + "vessel:" + mmsi;
        synchronized (foiMap) {
            if (!foiMap.containsKey(foiUID)) {
                MovingFeature foi = new MovingFeature();
                foi.setId(String.valueOf(mmsi));
                foi.setUniqueIdentifier(foiUID);
                foi.setDescription("AIS Marine Vessel " + mmsi);
                if (vesselName != null && !vesselName.isEmpty()) {
                    foi.setName(vesselName);
                } else {
                    foi.setName(String.valueOf(mmsi));
                }
                addFoi(foi);
                getLogger().info("Registered new vessel FOI: {}", foiUID);
            }
        }
        return foiUID;
    }

    public RtlSdrDevice getDevice() {
        return device;
    }

    public RtlSdrAudioRecorder getAudioRecorder() {
        return audioRecorder;
    }

    public boolean isRecordingAudio() {
        return audioRecorder != null && audioRecorder.isRecording();
    }

    public synchronized String setAudioRecording(boolean enable) throws CommandException {
        if (enable) {
            if (audioRecorder.isRecording()) {
                return audioRecorder.getCurrentFilePath();
            }
            try {
                String dir = config != null ? config.audioRecordingsDir : "recordings/rtlsdr";
                String modeName = config != null && config.audioMode != null ? config.audioMode.name() : "AUDIO";
                double freq = config != null ? config.centerFrequency : 98.0;
                String path = audioRecorder.startRecording(dir, freq, modeName);
                publishCurrentSettings();
                return path;
            } catch (IOException e) {
                throw new CommandException("Failed to start audio recording: " + e.getMessage(), e);
            }
        } else {
            String path = audioRecorder.stopRecording();
            publishCurrentSettings();
            return path;
        }
    }

    @Override
    protected void updateSensorDescription() {
        synchronized (sensorDescLock) {
            super.updateSensorDescription();

            SMLFactory smlFac = new SMLFactory();

            if (!sensorDescription.isSetDescription()) {
                sensorDescription.setDescription("RTL-SDR USB Software Defined Radio Receiver based on Realtek RTL2832U demodulator and RF tuner");
            }

            // Identification
            IdentifierList identifierList = smlFac.newIdentifierList();
            sensorDescription.addIdentification(identifierList);

            Term term = smlFac.newTerm();
            term.setDefinition(SWEHelper.getPropertyUri("Manufacturer"));
            term.setLabel("Manufacturer Name");
            term.setValue("Realtek / RTL-SDR");
            identifierList.addIdentifier(term);

            term = smlFac.newTerm();
            term.setDefinition(SWEHelper.getPropertyUri("ModelNumber"));
            term.setLabel("Model Number");
            term.setValue("RTL2832U");
            identifierList.addIdentifier(term);

            if (config != null && config.serialNumber != null && !config.serialNumber.isBlank()) {
                term = smlFac.newTerm();
                term.setDefinition(SWEHelper.getPropertyUri("SerialNumber"));
                term.setLabel("Serial Number");
                term.setValue(config.serialNumber);
                identifierList.addIdentifier(term);
            }

            term = smlFac.newTerm();
            term.setDefinition(SWEHelper.getPropertyUri("LongName"));
            term.setLabel("Long Name");
            term.setValue("RTL-SDR Software Defined Radio Receiver");
            identifierList.addIdentifier(term);

            term = smlFac.newTerm();
            term.setDefinition(SWEHelper.getPropertyUri("ShortName"));
            term.setLabel("Short Name");
            term.setValue("RTL-SDR");
            identifierList.addIdentifier(term);

            // Classification
            ClassifierList classifierList = smlFac.newClassifierList();
            sensorDescription.addClassification(classifierList);

            term = smlFac.newTerm();
            term.setDefinition(SWEHelper.getPropertyUri("SensorType"));
            term.setLabel("Sensor Type");
            term.setValue("Software Defined Radio Receiver");
            classifierList.addClassifier(term);

            term = smlFac.newTerm();
            term.setDefinition(SWEHelper.getPropertyUri("Application"));
            term.setLabel("Application");
            term.setValue("RF Spectrum Monitoring, Audio Demodulation, ADS-B Aircraft Tracking, Marine AIS Reception");
            classifierList.addClassifier(term);
        }
    }

    private void publishCurrentSettings() {
        if (outputSettings != null) {
            outputSettings.publishSettings(
                    getEffectiveCenterFrequency(),
                    getEffectiveSampleRate(),
                    config.tunerGain,
                    config.autoGain,
                    config.agcMode,
                    config.ppmCorrection,
                    device != null && device.isStreaming(),
                    audioRecorder != null && audioRecorder.isRecording()
            );
        }
    }
}
