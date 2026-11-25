/***************************** BEGIN LICENSE BLOCK ***************************
 The contents of this file are subject to the Mozilla Public License, v. 2.0.
 If a copy of the MPL was not distributed with this file, You can obtain one
 at http://mozilla.org/MPL/2.0/.

 Software distributed under the License is distributed on an "AS IS" basis,
 WITHOUT WARRANTY OF ANY KIND, either express or implied. See the License
 for the specific language governing rights and limitations under the License.

 Copyright (C) 2020-2026 Botts Innovative Research, Inc. All Rights Reserved.
 ******************************* END LICENSE BLOCK ***************************/
package org.sensorhub.impl.sensor.rtlsdr.dsp;

import org.sensorhub.impl.sensor.rtlsdr.RtlSdrConfig;
import org.sensorhub.impl.sensor.rtlsdr.RtlSdrDriver;
import org.sensorhub.impl.sensor.rtlsdr.lib.RtlSdrDevice;
import org.sensorhub.impl.sensor.rtlsdr.outputs.RtlSdrOutputSpectrum;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Arrays;

/**
 * Sequential step-and-dwell wideband sweep survey engine for RTL-SDR.
 * Sweeps a bandwidth (2 to 20 MHz in multiples of 2 MHz) by hopping across 2.0 MHz center frequencies,
 * capturing a settled 512-point complex FFT snapshot at each step from the continuous async stream,
 * and stitching the 500 clean bins (4 kHz resolution) from each hop into a master spectrum array.
 */
public class RtlSdrSweepEngine {
    private static final Logger log = LoggerFactory.getLogger(RtlSdrSweepEngine.class);

    private static final int FFT_SIZE = 512;
    private static final int BINS_PER_HOP = 500; // Middle 500 bins (indices 6 to 505) = exactly 2.000 MHz at 4 kHz/bin
    private static final int HOP_START_BIN = 6;

    private final RtlSdrDriver driver;
    private Thread sweepThread;
    private volatile boolean running = false;

    // Precomputed Hann window for 512-bin FFT
    private final float[] window = new float[FFT_SIZE];

    // Synchronization for snapshotting samples from continuous async stream
    private final Object sampleLock = new Object();
    private volatile boolean waitingForHopSample = false;
    private final byte[] hopSampleBuffer = new byte[FFT_SIZE * 2]; // 1024 complex samples = 2048 bytes

    public RtlSdrSweepEngine(RtlSdrDriver driver) {
        this.driver = driver;
        for (int i = 0; i < FFT_SIZE; i++) {
            window[i] = (float) (0.5 * (1.0 - Math.cos(2.0 * Math.PI * i / (FFT_SIZE - 1))));
        }
    }

    public synchronized void start() {
        if (running) return;
        running = true;
        waitingForHopSample = false;
        sweepThread = new Thread(this::sweepLoop, "RtlSdr-SweepSurvey");
        sweepThread.setDaemon(true);
        sweepThread.start();
        log.info("RTL-SDR Sweep Survey Engine started");
    }

    public synchronized void stop() {
        running = false;
        synchronized (sampleLock) {
            waitingForHopSample = false;
            sampleLock.notifyAll();
        }
        if (sweepThread != null) {
            sweepThread.interrupt();
            try {
                sweepThread.join(2000);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            sweepThread = null;
        }
        log.info("RTL-SDR Sweep Survey Engine stopped");
    }

    public boolean isRunning() {
        return running;
    }

    /**
     * Ingests live sample buffers dispatched from RtlSdrDevice's continuous async reader.
     * When waitingForHopSample is armed, snapshots the first 1024 complex samples and notifies the sweep thread.
     */
    public void onSamples(byte[] buffer, int len) {
        if (!running || !waitingForHopSample || buffer == null || len < FFT_SIZE * 2) {
            return;
        }
        synchronized (sampleLock) {
            if (waitingForHopSample) {
                int offset = len - FFT_SIZE * 2;
                System.arraycopy(buffer, offset, hopSampleBuffer, 0, FFT_SIZE * 2);
                waitingForHopSample = false;
                sampleLock.notifyAll();
            }
        }
    }

    private void sweepLoop() {
        float[] real = new float[FFT_SIZE];
        float[] imag = new float[FFT_SIZE];
        byte[] localSamples = new byte[FFT_SIZE * 2];
        long sweepCycles = 0;

        while (running && !Thread.currentThread().isInterrupted()) {
            try {
                RtlSdrConfig config = driver.getConfiguration();
                if (config == null || config.operatingMode != RtlSdrConfig.OperatingMode.SWEEP_SURVEY) {
                    Thread.sleep(50);
                    continue;
                }

                RtlSdrDevice dev = driver.getDevice();
                if (dev == null || !dev.isOpen()) {
                    Thread.sleep(100);
                    continue;
                }

                double startMhz = config.sweepStartFrequency;
                double stopMhz = config.sweepStopFrequency;

                // Validate and auto-align: span must be 2 to 20 MHz in 2 MHz multiples
                if (stopMhz <= startMhz) {
                    stopMhz = startMhz + 20.0;
                }
                double rawSpanMhz = stopMhz - startMhz;
                rawSpanMhz = Math.max(2.0, Math.min(20.0, rawSpanMhz));
                int numHops = (int) Math.round(rawSpanMhz / 2.0);
                if (numHops < 1) numHops = 1;
                if (numHops > 10) numHops = 10;
                double spanMhz = numHops * 2.0;
                stopMhz = startMhz + spanMhz;

                long startFreqHz = Math.round(startMhz * 1_000_000.0);
                long stopFreqHz = Math.round(stopMhz * 1_000_000.0);
                long totalSpanHz = stopFreqHz - startFreqHz;
                double centerFreqHz = (startFreqHz + stopFreqHz) / 2.0;

                // Total points at 4 kHz per bin (numHops * 500)
                int totalPoints = numHops * BINS_PER_HOP;
                float[] masterPowerDb = new float[totalPoints];
                Arrays.fill(masterPowerDb, -120.0f);
                float[] masterFreqAxis = new float[totalPoints];
                for (int i = 0; i < totalPoints; i++) {
                    masterFreqAxis[i] = (float) (startFreqHz + i * 4000.0);
                }

                int hopDelayMs = Math.max(0, config.sweepHopDelayMs);

                for (int hop = 0; hop < numHops && running; hop++) {
                    // Center frequency of this 2.0 MHz hop
                    long hopCenterHz = startFreqHz + (long) ((hop + 0.5) * 2_000_000L);

                    // 1. Retune hardware tuner center frequency
                    dev.setCenterFreq(hopCenterHz);

                    // 2. Wait explicit settling time for tuner PLL and buffer drain
                    if (hopDelayMs > 0) {
                        Thread.sleep(hopDelayMs);
                    }

                    if (!running) break;

                    // 3. Request fresh settled sample block from continuous async stream
                    synchronized (sampleLock) {
                        waitingForHopSample = true;
                        long waitStart = System.currentTimeMillis();
                        while (waitingForHopSample && running && (System.currentTimeMillis() - waitStart < 250)) {
                            sampleLock.wait(100);
                        }
                        if (waitingForHopSample) {
                            // Timed out awaiting samples for this hop
                            continue;
                        }
                        System.arraycopy(hopSampleBuffer, 0, localSamples, 0, FFT_SIZE * 2);
                    }

                    // 4. Compute Hann-windowed 512-point complex FFT
                    for (int i = 0; i < FFT_SIZE; i++) {
                        float iSample = ((localSamples[i * 2] & 0xFF) - 127.5f) / 127.5f;
                        float qSample = ((localSamples[i * 2 + 1] & 0xFF) - 127.5f) / 127.5f;
                        real[i] = iSample * window[i];
                        imag[i] = qSample * window[i];
                    }
                    RtlSdrOutputSpectrum.fft(real, imag, FFT_SIZE);

                    // 5. Shift FFT & convert to dBFS
                    float[] hopDb = new float[FFT_SIZE];
                    for (int i = 0; i < FFT_SIZE; i++) {
                        int shiftedIdx = (i + FFT_SIZE / 2) % FFT_SIZE;
                        float r = real[shiftedIdx];
                        float im = imag[shiftedIdx];
                        float magSq = r * r + im * im;
                        hopDb[i] = (magSq > 1e-12f) ? (float) (10.0 * Math.log10(magSq / FFT_SIZE)) : -120.0f;
                    }

                    // 6. Remove 0 Hz DC spike at bin 256 by linear interpolation
                    int centerBin = FFT_SIZE / 2;
                    hopDb[centerBin] = (hopDb[centerBin - 1] + hopDb[centerBin + 1]) * 0.5f;

                    // 7. Copy middle 500 clean bins (indices 6 to 505) directly into master spectrum
                    int masterOffset = hop * BINS_PER_HOP;
                    System.arraycopy(hopDb, HOP_START_BIN, masterPowerDb, masterOffset, BINS_PER_HOP);
                }

                // 8. Publish full stitched sweep frame
                if (running && config.operatingMode == RtlSdrConfig.OperatingMode.SWEEP_SURVEY) {
                    RtlSdrOutputSpectrum outSpec = driver.getOutputSpectrum();
                    if (outSpec != null) {
                        outSpec.publishSweepFrame(centerFreqHz, (int) totalSpanHz, masterFreqAxis, masterPowerDb);
                    }
                    sweepCycles++;
                    if (sweepCycles <= 1 || sweepCycles % 10 == 0) {
                        log.info("RTL-SDR Sweep Survey frame #{}: {} - {} MHz ({} hops, delay={} ms)",
                                sweepCycles, startMhz, stopMhz, numHops, hopDelayMs);
                    }
                }

                // 9. Inter-cycle delay between full sweeps
                int cycleDelayMs = Math.max(0, config.sweepCycleDelayMs);
                if (cycleDelayMs > 0 && running) {
                    Thread.sleep(cycleDelayMs);
                }

            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            } catch (Throwable t) {
                if (running) {
                    log.warn("Error in sweep loop: {}", t.getMessage());
                    try {
                        Thread.sleep(100);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }
    }
}
