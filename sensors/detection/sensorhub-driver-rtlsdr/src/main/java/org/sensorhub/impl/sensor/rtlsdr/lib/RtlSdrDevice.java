/***************************** BEGIN LICENSE BLOCK ***************************
 The contents of this file are subject to the Mozilla Public License, v. 2.0.
 If a copy of the MPL was not distributed with this file, You can obtain one
 at http://mozilla.org/MPL/2.0/.

 Software distributed under the License is distributed on an "AS IS" basis,
 WITHOUT WARRANTY OF ANY KIND, either express or implied. See the License
 for the specific language governing rights and limitations under the License.

 Copyright (C) 2020-2026 Botts Innovative Research, Inc. All Rights Reserved.
 ******************************* END LICENSE BLOCK ***************************/
package org.sensorhub.impl.sensor.rtlsdr.lib;

import com.sun.jna.Pointer;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.ptr.PointerByReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Thread-safe Java controller for an RTL2832-based USB SDR device.
 * Bridges application logic to native librtlsdr via {@link RtlSdrNative}.
 */
public class RtlSdrDevice {
    private static final Logger logger = LoggerFactory.getLogger(RtlSdrDevice.class);

    public static final int DEFAULT_BUF_NUM = 15;
    public static final int DEFAULT_BUF_LEN = 16 * 16384; // 262,144 bytes standard buffer (128k IQ samples)

    private final RtlSdrNative nativeLib;
    private Pointer devPointer = null;
    private int currentDeviceIndex = -1;
    private int currentDirectSamplingMode = -1;
    private volatile int currentSampleRate = -1;
    private Thread readerThread = null;
    private Thread dispatchThread = null;
    private BlockingQueue<byte[]> sampleQueue = null;
    private final AtomicLong droppedBuffers = new AtomicLong();
    private volatile boolean streaming = false;
    private final AtomicLong totalBytesReceived = new AtomicLong();

    private final List<SampleListener> listeners = new CopyOnWriteArrayList<>();

    public interface SampleListener {
        void onSamples(byte[] buffer, int len);
    }

    public RtlSdrDevice() {
        this.nativeLib = RtlSdrNative.INSTANCE;
    }

    public static int getDeviceCount() {
        return RtlSdrNative.INSTANCE.rtlsdr_get_device_count();
    }

    public static String getDeviceName(int index) {
        return RtlSdrNative.INSTANCE.rtlsdr_get_device_name(index);
    }

    public static int getIndexBySerial(String serial) {
        if (serial == null || serial.isBlank()) return -1;
        try {
            return RtlSdrNative.INSTANCE.rtlsdr_get_index_by_serial(serial);
        } catch (Throwable t) {
            return -1;
        }
    }

    public synchronized void open(int index) throws IOException {
        if (devPointer != null) {
            if (currentDeviceIndex == index) {
                logger.debug("RTL-SDR device index {} is already open, reusing handle", index);
                return;
            }
            close();
        }

        PointerByReference devRef = new PointerByReference();
        int rc = -1;

        // Retry up to 5 times with backoff in case the OS USB stack is still releasing the WinUSB interface
        for (int attempt = 1; attempt <= 5; attempt++) {
            rc = nativeLib.rtlsdr_open(devRef, index);
            if (rc == 0) {
                break;
            }
            logger.warn("rtlsdr_open attempt {} returned {}, retrying in 250ms...", attempt, rc);
            if (attempt < 5) {
                try {
                    Thread.sleep(250);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        if (rc < 0) {
            throw new IOException("Failed to open RTL-SDR device index " + index + " (code: " + rc + ")");
        }
        devPointer = devRef.getValue();
        currentDeviceIndex = index;
        currentDirectSamplingMode = 0;
        currentSampleRate = -1;
        logger.info("Successfully opened RTL-SDR device index: {}", index);
    }

    public void close() {
        // Stop the reader thread first, outside the device lock, so it can finish its last read
        stopStreaming();

        synchronized (this) {
            if (devPointer == null) {
                return;
            }
            try {
                int rc = nativeLib.rtlsdr_close(devPointer);
                if (rc < 0) {
                    logger.warn("RTL-SDR device close returned code: {}", rc);
                } else {
                    logger.info("Closed RTL-SDR device");
                }
            } catch (Throwable t) {
                logger.warn("Error closing RTL-SDR device: {}", t.getMessage());
            } finally {
                devPointer = null;
                currentDeviceIndex = -1;
                currentDirectSamplingMode = -1;
                currentSampleRate = -1;
            }
            try {
                // Give the Windows USB stack a moment to release the WinUSB interface
                Thread.sleep(250);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
    }

    public synchronized boolean isOpen() {
        return devPointer != null;
    }

    public synchronized int getCurrentDeviceIndex() {
        return currentDeviceIndex;
    }

    public synchronized void setCenterFreq(long freqHz) throws IOException {
        ensureOpen();
        int rc = nativeLib.rtlsdr_set_center_freq(devPointer, (int) freqHz);
        if (rc < 0) {
            throw new IOException("Failed to set center frequency (code: " + rc + ")");
        }
    }

    public synchronized long getCenterFreq() throws IOException {
        ensureOpen();
        int freq = nativeLib.rtlsdr_get_center_freq(devPointer);
        if (freq == 0) {
            throw new IOException("Failed to get center frequency");
        }
        return Integer.toUnsignedLong(freq);
    }

    public synchronized void setSampleRate(int rateHz) throws IOException {
        ensureOpen();
        if (rateHz == currentSampleRate) {
            return;
        }
        int rc = nativeLib.rtlsdr_set_sample_rate(devPointer, rateHz);
        if (rc < 0) {
            throw new IOException("Failed to set sample rate (code: " + rc + ")");
        }
        currentSampleRate = rateHz;
    }

    public synchronized int getSampleRate() throws IOException {
        ensureOpen();
        int rate = nativeLib.rtlsdr_get_sample_rate(devPointer);
        if (rate == 0) {
            throw new IOException("Failed to get sample rate");
        }
        return rate;
    }

    public synchronized void setTunerGainMode(boolean manual) throws IOException {
        ensureOpen();
        int rc = nativeLib.rtlsdr_set_tuner_gain_mode(devPointer, manual ? 1 : 0);
        if (rc < 0) {
            throw new IOException("Failed to set tuner gain mode (code: " + rc + ")");
        }
    }

    public synchronized void setTunerGain(int gainTenthsDb) throws IOException {
        ensureOpen();
        int rc = nativeLib.rtlsdr_set_tuner_gain(devPointer, gainTenthsDb);
        if (rc < 0) {
            throw new IOException("Failed to set tuner gain (code: " + rc + ")");
        }
    }

    public synchronized int getTunerGain() throws IOException {
        ensureOpen();
        return nativeLib.rtlsdr_get_tuner_gain(devPointer);
    }

    public synchronized int[] getTunerGains() throws IOException {
        ensureOpen();
        int count = nativeLib.rtlsdr_get_tuner_gains(devPointer, null);
        if (count <= 0) {
            return new int[0];
        }
        int[] gains = new int[count];
        nativeLib.rtlsdr_get_tuner_gains(devPointer, gains);
        return gains;
    }

    public synchronized void setAgcMode(boolean digitalAgc) throws IOException {
        ensureOpen();
        int rc = nativeLib.rtlsdr_set_agc_mode(devPointer, digitalAgc ? 1 : 0);
        if (rc < 0) {
            throw new IOException("Failed to set digital AGC mode (code: " + rc + ")");
        }
    }

    public synchronized void setFreqCorrection(int ppm) throws IOException {
        ensureOpen();
        int rc = nativeLib.rtlsdr_set_freq_correction(devPointer, ppm);
        if (rc < 0) {
            throw new IOException("Failed to set frequency correction (code: " + rc + ")");
        }
    }

    public synchronized int getFreqCorrection() throws IOException {
        ensureOpen();
        return nativeLib.rtlsdr_get_freq_correction(devPointer);
    }

    public synchronized void setDirectSampling(int mode) throws IOException {
        ensureOpen();
        if (mode == currentDirectSamplingMode) {
            return;
        }
        int rc = nativeLib.rtlsdr_set_direct_sampling(devPointer, mode);
        if (rc < 0) {
            throw new IOException("Failed to set direct sampling mode (code: " + rc + ")");
        }
        currentDirectSamplingMode = mode;
    }

    public synchronized void setBiasTee(boolean enable) throws IOException {
        ensureOpen();
        int rc = nativeLib.rtlsdr_set_bias_tee(devPointer, enable ? 1 : 0);
        if (rc < 0) {
            throw new IOException("Failed to set bias tee (code: " + rc + ")");
        }
    }

    public void addSampleListener(SampleListener listener) {
        listeners.add(listener);
    }

    public void removeSampleListener(SampleListener listener) {
        listeners.remove(listener);
    }

    public void clearSampleListeners() {
        listeners.clear();
    }

    public synchronized void startStreaming() throws IOException {
        startStreaming(DEFAULT_BUF_NUM, DEFAULT_BUF_LEN);
    }

    /**
     * Starts continuous streaming using blocking rtlsdr_read_sync calls on a dedicated thread.
     * <p>
     * Synchronous reads are used instead of rtlsdr_read_async because the bundled librtlsdr
     * (v0.5.3) frees async transfers on cancel while libusb on Windows may still reference them,
     * which crashes the subsequent rtlsdr_close and leaves the USB interface claimed (open then
     * fails with -3 until the JVM exits).
     *
     * @param bufNum unused, kept for API compatibility
     * @param bufLen bytes per read (must be a multiple of 512)
     */
    public synchronized void startStreaming(int bufNum, int bufLen) throws IOException {
        ensureOpen();
        if (streaming) {
            return;
        }

        int rc = nativeLib.rtlsdr_reset_buffer(devPointer);
        if (rc < 0) {
            throw new IOException("Failed to reset RTL-SDR buffer (code: " + rc + ")");
        }
        streaming = true;
        totalBytesReceived.set(0);
        droppedBuffers.set(0);

        // Reading and processing run on separate threads so a USB read is always pending:
        // if listeners (FFT, stereo demod) ran on the reader thread, the dongle's small
        // internal FIFO would overflow during processing and samples would be lost.
        // Capacity ~2 s of samples at 2 MS/s with the default 15 x 256 KB.
        final BlockingQueue<byte[]> queue = new ArrayBlockingQueue<>(Math.max(8, bufNum * 2));
        sampleQueue = queue;

        final Pointer dev = devPointer;
        final int readLen = Math.max(512, (bufLen / 512) * 512);
        Thread reader = new Thread(() -> readLoop(dev, readLen, queue), "RtlSdr-SyncReader");
        reader.setDaemon(true);
        reader.setPriority(Thread.MAX_PRIORITY);
        Thread dispatcher = new Thread(() -> dispatchLoop(queue), "RtlSdr-SampleDispatch");
        dispatcher.setDaemon(true);
        readerThread = reader;
        dispatchThread = dispatcher;
        dispatcher.start();
        reader.start();
    }

    private void readLoop(Pointer dev, int readLen, BlockingQueue<byte[]> queue) {
        logger.info("Starting RTL-SDR sync read streaming (bufLen={})...", readLen);
        IntByReference nRead = new IntByReference();
        long lastDropLog = 0;
        try {
            while (streaming) {
                // Fresh buffer per read: listeners may keep a reference to the array
                int want = readLengthForRate(readLen, currentSampleRate);
                byte[] buf = new byte[want];
                int rc = nativeLib.rtlsdr_read_sync(dev, buf, want, nRead);
                if (!streaming) {
                    break;
                }
                if (rc < 0) {
                    logger.error("RTL-SDR sync read failed (code: {}), stopping stream", rc);
                    break;
                }
                int len = nRead.getValue();
                if (len <= 0) {
                    continue;
                }
                if (len < want) {
                    buf = Arrays.copyOf(buf, len);
                }
                totalBytesReceived.addAndGet(len);

                // Never block the reader: if processing falls behind, drop the oldest
                // buffer to keep latency bounded and report it
                if (!queue.offer(buf)) {
                    queue.poll();
                    queue.offer(buf);
                    long dropped = droppedBuffers.incrementAndGet();
                    long now = System.currentTimeMillis();
                    if (now - lastDropLog > 5000) {
                        lastDropLog = now;
                        logger.warn("RTL-SDR sample processing is falling behind: {} buffers dropped so far", dropped);
                    }
                }
            }
        } catch (Throwable t) {
            if (streaming) {
                logger.error("Error during RTL-SDR sync read", t);
            }
        } finally {
            streaming = false;
            logger.debug("RTL-SDR sync read loop ended");
        }
    }

    /**
     * Keeps each buffer about as long in time as a full buffer at 2.048 MS/s (~64 ms), so at low
     * sample rates (e.g. 288 kHz in AIS mode) consumers such as the spectrum display still get
     * frequent updates. Rates of 2.048 MS/s and above use the full buffer length unchanged.
     */
    static int readLengthForRate(int fullLen, int rateHz) {
        if (rateHz <= 0 || rateHz >= 2_048_000) {
            return fullLen;
        }
        int len = (int) ((long) fullLen * rateHz / 2_048_000L);
        return Math.max(16 * 512, (len / 512) * 512);
    }

    private void dispatchLoop(BlockingQueue<byte[]> queue) {
        long count = 0;
        try {
            while (streaming || !queue.isEmpty()) {
                byte[] buf = queue.poll(100, TimeUnit.MILLISECONDS);
                if (buf == null) {
                    continue;
                }
                if (!streaming) {
                    break; // stopping: discard what is left
                }
                if (++count % 20 == 1) {
                    logger.debug("Received RTL-SDR sample buffer: len={}, totalBytes={}, queued={}, dropped={}",
                            buf.length, totalBytesReceived.get(), queue.size(), droppedBuffers.get());
                }
                for (SampleListener listener : listeners) {
                    try {
                        listener.onSamples(buf, buf.length);
                    } catch (Exception e) {
                        logger.error("Error in RTL-SDR sample listener", e);
                    }
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            queue.clear();
            logger.debug("RTL-SDR sample dispatch loop ended");
        }
    }

    /**
     * @return number of sample buffers dropped because processing could not keep up
     */
    public long getDroppedBufferCount() {
        return droppedBuffers.get();
    }

    public void stopStreaming() {
        Thread reader;
        Thread dispatcher;
        synchronized (this) {
            streaming = false;
            reader = readerThread;
            dispatcher = dispatchThread;
            readerThread = null;
            dispatchThread = null;
            sampleQueue = null;
        }
        // Join outside the lock: a read returns within one buffer period (~65 ms at 2 MS/s),
        // and the dispatcher finishes its current listener call
        joinQuietly(reader, "reader");
        joinQuietly(dispatcher, "sample dispatch");
    }

    private void joinQuietly(Thread t, String name) {
        if (t == null || t == Thread.currentThread()) {
            return;
        }
        try {
            t.join(3000);
            if (t.isAlive()) {
                logger.warn("RTL-SDR {} thread did not exit within 3 s", name);
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    public boolean isStreaming() {
        return streaming;
    }

    public synchronized int readSync(byte[] buffer, int len) throws IOException {
        ensureOpen();
        IntByReference nRead = new IntByReference();
        int rc = nativeLib.rtlsdr_read_sync(devPointer, buffer, len, nRead);
        if (rc < 0) {
            throw new IOException("Failed sync read from RTL-SDR device (code: " + rc + ")");
        }
        return nRead.getValue();
    }

    public synchronized void resetBuffer() throws IOException {
        ensureOpen();
        int rc = nativeLib.rtlsdr_reset_buffer(devPointer);
        if (rc < 0) {
            throw new IOException("Failed to reset RTL-SDR buffer (code: " + rc + ")");
        }
    }

    private void ensureOpen() throws IOException {
        if (devPointer == null) {
            throw new IOException("RTL-SDR device is not open");
        }
    }
}
