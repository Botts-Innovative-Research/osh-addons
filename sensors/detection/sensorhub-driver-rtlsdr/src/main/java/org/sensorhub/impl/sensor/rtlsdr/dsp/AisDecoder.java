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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.List;

/**
 * Real-time Marine AIS (Automatic Identification System) receiver and decoder.
 * Simultaneously processes Channel A (161.975 MHz, -25 kHz IF) and Channel B (162.025 MHz, +25 kHz IF).
 * Performs complex channel mixing, two-stage anti-alias filtering and decimation (CIC3, then a
 * windowed-sinc FIR), GMSK discriminator demodulation, DPLL symbol clock recovery,
 * NRZI decoding, HDLC bit unstuffing, CRC-16 (CCITT) validation, and AIS message parsing.
 */
public class AisDecoder {
    private static final Logger log = LoggerFactory.getLogger(AisDecoder.class);

    public static final int AIS_BAUD_RATE = 9600;
    // Per-channel processing rates, e.g. 2.048 MS/s -> 256 kHz (CIC3, /8) -> 64 kHz (FIR, /4),
    // or in AIS mode 288 kHz -> (no CIC stage) -> 57.6 kHz (FIR, /5), 6 samples per symbol
    private static final int STAGE1_TARGET_RATE = 256_000;
    public static final int CHANNEL_SAMPLE_RATE = 64_000; // 6.67 samples per symbol
    // Channel filter -6 dB point. Measured on a 10-minute real capture (364 strong bursts): 6-7 kHz
    // decodes all of them, 10 kHz loses ~23% to extra noise and interference. 7 kHz still passes
    // the GMSK signal with +-3 kHz of tuning error.
    private static final double CHANNEL_CUTOFF_HZ = 7_000.0;
    private static final int STAGE2_TAPS = 201;

    // Frequency-offset tracker (removes dongle tuning error from the discriminator output).
    // It only runs while a signal is present (squelch), so noise between bursts can't drag it
    // away and the estimate carries over to the next burst. At the start of a burst it tracks
    // fast through the 24-bit 0101 preamble, which has no bias; then slowly, so runs of equal
    // bits inside the message don't pull the decision threshold toward their own level.
    private static final float OFFSET_TRACK_FAST_SYMBOLS = 5.0f;
    private static final float OFFSET_TRACK_SLOW_SYMBOLS = 100.0f;
    private static final float FAST_TRACK_SYMBOLS = 24.0f;      // length of the AIS preamble

    // Squelch: signal present when power is this far above the tracked noise floor
    private static final float SQUELCH_OPEN_RATIO = 4.0f;      // +6 dB
    private static final float SQUELCH_CLOSE_RATIO = 2.0f;     // +3 dB (hysteresis)
    private static final float POWER_SMOOTH_SYMBOLS = 2.0f;
    private static final float NOISE_TRACK_SYMBOLS = 2000.0f;
    private static final float SQUELCH_WARMUP_SYMBOLS = 50.0f;    // filters filling up after start
    private static final float MAX_BURST_SYMBOLS = 1400.0f;       // 5-slot message is ~1280 bits

    // Symbol clock loop gain (fraction of the timing error corrected per zero crossing)
    private static final float PLL_GAIN = 0.15f;


    // Filter design for the current input rate (rebuilt if the rate changes)
    private int designedRate = -1;
    private int dec1, dec2;
    private float[] taps1, taps2;
    private float sps, fastAlpha, slowAlpha, powerAlpha, noiseAlpha, fastTrackSamples, warmupSamples, maxBurstSamples;

    public static class VesselState {
        public long mmsi;
        public int messageId;
        public String vesselName = "";
        public String callsign = "";
        public String shipType = "";
        public String navStatus = "Under way using engine";
        public double lat = Double.NaN;
        public double lon = Double.NaN;
        public double sog = Double.NaN; // Speed over ground in knots
        public double cog = Double.NaN; // Course over ground in degrees
        public double heading = Double.NaN; // True heading in degrees
        public boolean positionAccuracy = false;
        public long lastSeenTime = System.currentTimeMillis();
    }

    public interface AisListener {
        void onVesselUpdate(VesselState state);
    }

    private final List<AisListener> listeners = new CopyOnWriteArrayList<>();
    private final Map<Long, VesselState> vesselMap = new ConcurrentHashMap<>();

    // Sub-channel receiver for a single AIS frequency (+25 kHz or -25 kHz)
    private static class AisChannelReceiver {
        final double ifFreqHz;

        // Mixer oscillator, kept as a rotating unit phasor (renormalized each buffer)
        double oscRe = 1.0, oscIm = 0.0;
        double rotRe = 1.0, rotIm = 0.0; // per-sample rotation exp(-j*2pi*f/fs) applied as conj below

        // Stage 1 (CIC3) and stage 2 (FIR) input histories, doubled so a window is contiguous
        float[] h1I, h1Q, h2I, h2Q;
        int h1Pos, h2Pos, h1Count, h2Count;

        float lastI = 0.0f;
        float lastQ = 0.0f;

        // Frequency offset tracker (removes tuning error from the discriminator output)
        float discMean = 0.0f;

        // Squelch state
        float power = 0.0f;
        float noiseFloor = 0.0f;
        int warmup = 0;
        boolean signalPresent = false;
        int samplesSinceOpen = 0;

        // DPLL Clock Recovery
        float pllPhase = 0.0f;
        float lastDisc = 0.0f;

        // NRZI and HDLC Deframer
        boolean lastBitLevel = false;
        int consecutiveOnes = 0;
        boolean inFrame = false;
        boolean awaitFlagEnd = false; // next bit is the trailing 0 of an HDLC flag
        final byte[] frameBuffer = new byte[128];
        int frameBitLen = 0;

        AisChannelReceiver(double ifFreqHz) {
            this.ifFreqHz = ifFreqHz;
        }

        void allocate(int len1, int len2) {
            h1I = new float[2 * len1];
            h1Q = new float[2 * len1];
            h2I = new float[2 * len2];
            h2Q = new float[2 * len2];
            h1Pos = h2Pos = h1Count = h2Count = 0;
            warmup = 0;
            signalPresent = false;
        }

        void resetFrame() {
            inFrame = false;
            awaitFlagEnd = false;
            frameBitLen = 0;
            consecutiveOnes = 0;
        }
    }

    private final AisChannelReceiver channelA = new AisChannelReceiver(-25000.0); // 161.975 MHz
    private final AisChannelReceiver channelB = new AisChannelReceiver(25000.0);  // 162.025 MHz

    private static final String[] NAV_STATUS_STRINGS = {
            "Under way using engine",
            "At anchor",
            "Not under command",
            "Restricted manoeuverability",
            "Constrained by her draught",
            "Moored",
            "Aground",
            "Engaged in Fishing",
            "Under way sailing",
            "Reserved for future amendment (HSC)",
            "Reserved for future amendment (WIG)",
            "Reserved for future use",
            "Reserved for future use",
            "Reserved for future use",
            "AIS-SART active",
            "Not defined"
    };

    // Message 21 aid-to-navigation types (ITU-R M.1371, table 74)
    private static final String[] ATON_TYPE_STRINGS = {
            "Unspecified",
            "Reference point",
            "RACON",
            "Fixed structure off shore",
            "Spare",
            "Light, without sectors",
            "Light, with sectors",
            "Leading Light Front",
            "Leading Light Rear",
            "Beacon, Cardinal N",
            "Beacon, Cardinal E",
            "Beacon, Cardinal S",
            "Beacon, Cardinal W",
            "Beacon, Port hand",
            "Beacon, Starboard hand",
            "Beacon, Preferred Channel port hand",
            "Beacon, Preferred Channel starboard hand",
            "Beacon, Isolated danger",
            "Beacon, Safe water",
            "Beacon, Special mark",
            "Cardinal Mark N",
            "Cardinal Mark E",
            "Cardinal Mark S",
            "Cardinal Mark W",
            "Port hand Mark",
            "Starboard hand Mark",
            "Preferred Channel Port hand",
            "Preferred Channel Starboard hand",
            "Isolated danger",
            "Safe Water",
            "Special Mark",
            "Light Vessel / LANBY / Rigs"
    };

    public void addListener(AisListener listener) {
        listeners.add(listener);
    }

    public void removeListener(AisListener listener) {
        listeners.remove(listener);
    }

    public Map<Long, VesselState> getVesselMap() {
        return vesselMap;
    }

    /**
     * Process raw RTL-SDR I/Q samples centered at 162.000 MHz.
     */
    public synchronized void processSamples(byte[] buffer, int len, int inRateHz) {
        int numPairs = len / 2;
        if (numPairs <= 0 || inRateHz <= 0) return;

        if (inRateHz != designedRate) {
            designFilters(inRateHz);
        }

        for (int i = 0; i < numPairs; i++) {
            float inI = ((buffer[i * 2] & 0xFF) - 127.5f) / 127.5f;
            float inQ = ((buffer[i * 2 + 1] & 0xFF) - 127.5f) / 127.5f;
            processSampleForChannel(channelA, inI, inQ);
            processSampleForChannel(channelB, inI, inQ);
        }

        renormalize(channelA);
        renormalize(channelB);
    }

    /**
     * Stage 1: CIC3 (three cascaded moving averages) decimating to ~256 kHz. Its response nulls
     * sit exactly on the bands that fold back onto the channel, so strong nearby signals (e.g.
     * NOAA weather radio at 162.40-162.55 MHz) don't alias in. Stage 2: windowed-sinc low-pass
     * decimating to ~64 kHz, which sets the channel bandwidth.
     */
    private void designFilters(int inRateHz) {
        designedRate = inRateHz;
        dec1 = Math.max(1, Math.round((float) inRateHz / STAGE1_TARGET_RATE));
        double rate1 = inRateHz / (double) dec1;
        dec2 = Math.max(1, (int) Math.round(rate1 / CHANNEL_SAMPLE_RATE));
        double outRate = rate1 / dec2;
        sps = (float) (outRate / AIS_BAUD_RATE);
        fastAlpha = 1.0f / (OFFSET_TRACK_FAST_SYMBOLS * sps);
        slowAlpha = 1.0f / (OFFSET_TRACK_SLOW_SYMBOLS * sps);
        powerAlpha = 1.0f / (POWER_SMOOTH_SYMBOLS * sps);
        noiseAlpha = 1.0f / (NOISE_TRACK_SYMBOLS * sps);
        fastTrackSamples = FAST_TRACK_SYMBOLS * sps;
        warmupSamples = SQUELCH_WARMUP_SYMBOLS * sps;
        maxBurstSamples = MAX_BURST_SYMBOLS * sps;

        // CIC3 impulse response = box * box * box
        double[] box = new double[dec1];
        java.util.Arrays.fill(box, 1.0);
        double[] cic = convolve(convolve(box, box), box);
        taps1 = normalize(cic);

        // Blackman-windowed sinc
        double[] h = new double[STAGE2_TAPS];
        double fc = CHANNEL_CUTOFF_HZ / rate1;
        int m = STAGE2_TAPS - 1;
        for (int n = 0; n < STAGE2_TAPS; n++) {
            double x = n - m / 2.0;
            double sinc = x == 0 ? 2 * fc : Math.sin(2 * Math.PI * fc * x) / (Math.PI * x);
            double w = 0.42 - 0.5 * Math.cos(2 * Math.PI * n / m) + 0.08 * Math.cos(4 * Math.PI * n / m);
            h[n] = sinc * w;
        }
        taps2 = normalize(h);

        for (AisChannelReceiver ch : new AisChannelReceiver[] {channelA, channelB}) {
            double inc = 2.0 * Math.PI * ch.ifFreqHz / inRateHz;
            ch.rotRe = Math.cos(inc);
            ch.rotIm = Math.sin(inc);
        }
        channelA.allocate(taps1.length, taps2.length);
        channelB.allocate(taps1.length, taps2.length);
    }

    private static double[] convolve(double[] a, double[] b) {
        double[] r = new double[a.length + b.length - 1];
        for (int i = 0; i < a.length; i++)
            for (int j = 0; j < b.length; j++)
                r[i + j] += a[i] * b[j];
        return r;
    }

    private static float[] normalize(double[] h) {
        double sum = 0;
        for (double v : h) sum += v;
        float[] f = new float[h.length];
        for (int i = 0; i < h.length; i++) f[i] = (float) (h[i] / sum);
        return f;
    }

    /** Keeps the oscillator at unit magnitude so rounding errors can't build up */
    private static void renormalize(AisChannelReceiver ch) {
        double mag = Math.hypot(ch.oscRe, ch.oscIm);
        ch.oscRe /= mag;
        ch.oscIm /= mag;
    }

    private void processSampleForChannel(AisChannelReceiver ch, float inI, float inQ) {
        // Shift the channel to 0 Hz: multiply by exp(-j * 2pi * f * t)
        float cosVal = (float) ch.oscRe;
        float sinVal = (float) ch.oscIm;
        float mixI = inI * cosVal + inQ * sinVal;
        float mixQ = inQ * cosVal - inI * sinVal;
        double re = ch.oscRe * ch.rotRe - ch.oscIm * ch.rotIm;
        ch.oscIm = ch.oscRe * ch.rotIm + ch.oscIm * ch.rotRe;
        ch.oscRe = re;

        // Stage 1: CIC3, evaluated only on output samples
        int len1 = taps1.length;
        ch.h1I[ch.h1Pos] = ch.h1I[ch.h1Pos + len1] = mixI;
        ch.h1Q[ch.h1Pos] = ch.h1Q[ch.h1Pos + len1] = mixQ;
        if (++ch.h1Pos == len1) ch.h1Pos = 0;
        if (++ch.h1Count < dec1) return;
        ch.h1Count = 0;
        float s1I = 0, s1Q = 0;
        for (int k = 0, p = ch.h1Pos; k < len1; k++, p++) {
            s1I += taps1[k] * ch.h1I[p];
            s1Q += taps1[k] * ch.h1Q[p];
        }

        // Stage 2: FIR low-pass, evaluated only on output samples
        int len2 = taps2.length;
        ch.h2I[ch.h2Pos] = ch.h2I[ch.h2Pos + len2] = s1I;
        ch.h2Q[ch.h2Pos] = ch.h2Q[ch.h2Pos + len2] = s1Q;
        if (++ch.h2Pos == len2) ch.h2Pos = 0;
        if (++ch.h2Count < dec2) return;
        ch.h2Count = 0;
        float bbI = 0, bbQ = 0;
        for (int k = 0, p = ch.h2Pos; k < len2; k++, p++) {
            bbI += taps2[k] * ch.h2I[p];
            bbQ += taps2[k] * ch.h2Q[p];
        }

        demodulate(ch, bbI, bbQ);
    }

    /** Updates the channel squelch with one sample's power; returns true while a signal is present */
    private boolean updateSquelch(AisChannelReceiver ch, float p) {
        ch.power += (p - ch.power) * powerAlpha;

        // Learn the noise floor once the filters have filled (their first outputs are ~0)
        if (ch.warmup < warmupSamples) {
            ch.warmup++;
            ch.noiseFloor = ch.power;
            return false;
        }

        if (ch.signalPresent) {
            ch.samplesSinceOpen++;
            if (ch.power < ch.noiseFloor * SQUELCH_CLOSE_RATIO) {
                ch.signalPresent = false;
            } else if (ch.samplesSinceOpen > maxBurstSamples) {
                // Longer than any AIS transmission: a steady carrier or a raised noise level
                ch.noiseFloor = ch.power;
                ch.signalPresent = false;
            }
        } else {
            // Follow the noise floor between bursts; drop quickly if it was overestimated
            float a = ch.power < ch.noiseFloor ? noiseAlpha * 20 : noiseAlpha;
            ch.noiseFloor += (ch.power - ch.noiseFloor) * a;
            if (ch.power > ch.noiseFloor * SQUELCH_OPEN_RATIO) {
                ch.signalPresent = true;
                ch.samplesSinceOpen = 0;
            }
        }
        return ch.signalPresent;
    }

    private void demodulate(AisChannelReceiver ch, float bbI, float bbQ) {
        {
            // GMSK FM Discriminator: delta angle = arg(s[n] * conj(s[n-1]))
            float dot = bbI * ch.lastI + bbQ * ch.lastQ;
            float cross = bbQ * ch.lastI - bbI * ch.lastQ;
            ch.lastI = bbI;
            ch.lastQ = bbQ;

            float rawDisc = (float) Math.atan2(cross, dot);

            // Remove the average frequency offset (dongle tuning error) so the bit decision
            // threshold stays centered between the +/-2.4 kHz GMSK deviations
            if (updateSquelch(ch, bbI * bbI + bbQ * bbQ)) {
                float a = ch.samplesSinceOpen < fastTrackSamples ? fastAlpha : slowAlpha;
                ch.discMean += (rawDisc - ch.discMean) * a;
            }
            float disc = rawDisc - ch.discMean;

            // Symbol Timing Recovery (DPLL): zero crossings should fall mid-way between samples
            boolean zeroCross = (ch.lastDisc < 0.0f && disc >= 0.0f) || (ch.lastDisc >= 0.0f && disc < 0.0f);
            ch.lastDisc = disc;

            if (zeroCross) {
                // Adjust clock phase toward zero crossing
                float phaseError = ch.pllPhase - sps / 2.0f;
                ch.pllPhase -= phaseError * PLL_GAIN;
            }

            ch.pllPhase += 1.0f;
            if (ch.pllPhase >= sps) {
                ch.pllPhase -= sps;

                // Sample symbol at eye center
                boolean bitLevel = (disc > 0.0f);
                feedDemodulatedBit(ch, bitLevel);
            }
        }
    }

    /**
     * NRZI Decoding, HDLC Flag detection, Bit Unstuffing, and CRC-16 check.
     */
    private void feedDemodulatedBit(AisChannelReceiver ch, boolean bitLevel) {
        // NRZI: no transition = 1, transition = 0
        boolean bit = (bitLevel == ch.lastBitLevel);
        ch.lastBitLevel = bitLevel;

        // The bit after six 1s must be the flag's closing 0; a 1 means abort/idle (7+ ones)
        if (ch.awaitFlagEnd) {
            ch.awaitFlagEnd = false;
            if (bit) {
                ch.inFrame = false;
                ch.frameBitLen = 0;
                ch.consecutiveOnes = 7; // no new flag until a 0 has been seen
            } else {
                ch.consecutiveOnes = 0;
            }
            return;
        }

        if (bit) {
            ch.consecutiveOnes++;
            if (ch.consecutiveOnes == 6) {
                // HDLC flag 01111110. Its leading 0 and first five 1s were stored as data.
                if (ch.inFrame) {
                    int dataBits = ch.frameBitLen - 6;
                    if (dataBits >= 168 && dataBits <= 1024) {
                        checkAndParseFrame(ch.frameBuffer, dataBits);
                    }
                }
                // Every flag may also open the next frame. Restarting here (rather than only
                // when idle) means a false frame started by noise can't swallow the real start flag.
                ch.inFrame = true;
                ch.frameBitLen = 0;
                ch.awaitFlagEnd = true;
                ch.consecutiveOnes = 0;
                return;
            }
        } else {
            if (ch.consecutiveOnes == 5) {
                // Bit unstuffing: a 0 after five 1s was inserted by the transmitter
                ch.consecutiveOnes = 0;
                return;
            }
            ch.consecutiveOnes = 0;
        }

        if (ch.inFrame) {
            // HDLC sends each octet least-significant bit first
            int bytePos = ch.frameBitLen / 8;
            int bitPos = ch.frameBitLen % 8;
            if (bytePos < ch.frameBuffer.length) {
                if (bit) {
                    ch.frameBuffer[bytePos] |= (1 << bitPos);
                } else {
                    ch.frameBuffer[bytePos] &= ~(1 << bitPos);
                }
                ch.frameBitLen++;
            } else {
                ch.resetFrame(); // Frame too long
            }
        }
    }

    /**
     * HDLC CRC-16 check (CCITT, polynomial 0x1021, initial 0xFFFF, inverted).
     */
    private void checkAndParseFrame(byte[] buffer, int bitLen) {
        if (bitLen % 8 != 0) return; // AIS frames are whole octets
        int byteLen = bitLen / 8;
        if (byteLen < 4) return;

        // Compute CRC across payload excluding last 2 bytes of FCS
        int fcs = ((buffer[byteLen - 1] & 0xFF) << 8) | (buffer[byteLen - 2] & 0xFF);
        int crc = 0xFFFF;

        for (int i = 0; i < byteLen - 2; i++) {
            int b = buffer[i] & 0xFF;
            for (int bit = 0; bit < 8; bit++) {
                boolean bitVal = ((b >> bit) & 1) == 1;
                boolean crcBit = ((crc & 1) == 1);
                crc >>= 1;
                if (bitVal ^ crcBit) {
                    crc ^= 0x8408; // Reversed 0x1021 for LSB-first
                }
            }
        }
        crc = (~crc) & 0xFFFF;

        if (crc == fcs) {
            parseAisMessage(buffer, bitLen - 16);
        }
    }

    /**
     * Parse decoded AIS message bitfields.
     */
    private void parseAisMessage(byte[] data, int payloadBits) {
        if (payloadBits < 38) return;

        int msgType = extractBits(data, 0, 6);
        long mmsi = extractBitsLong(data, 8, 30);
        if (mmsi <= 0 || mmsi > 999999999L) return;

        VesselState state = vesselMap.computeIfAbsent(mmsi, k -> {
            VesselState v = new VesselState();
            v.mmsi = k;
            return v;
        });
        state.messageId = msgType;
        state.lastSeenTime = System.currentTimeMillis();

        // Types 1, 2, 3: Position Report Class A
        if ((msgType == 1 || msgType == 2 || msgType == 3) && payloadBits >= 137) {
            int navStatusIdx = extractBits(data, 38, 4);
            if (navStatusIdx >= 0 && navStatusIdx < NAV_STATUS_STRINGS.length) {
                state.navStatus = NAV_STATUS_STRINGS[navStatusIdx];
            }

            int rawSog = extractBits(data, 50, 10);
            if (rawSog != 1023) {
                state.sog = rawSog / 10.0;
            }

            state.positionAccuracy = (extractBits(data, 60, 1) == 1);

            int rawLon = extractSignedBits(data, 61, 28);
            int rawLat = extractSignedBits(data, 89, 27);

            if (rawLon != 0x6791AC0 && rawLat != 0x3412140) {
                double lon = rawLon / 600000.0;
                double lat = rawLat / 600000.0;
                if (lat >= -90.0 && lat <= 90.0 && lon >= -180.0 && lon <= 180.0) {
                    state.lat = Math.round(lat * 100000.0) / 100000.0;
                    state.lon = Math.round(lon * 100000.0) / 100000.0;
                }
            }

            int rawCog = extractBits(data, 116, 12);
            if (rawCog != 3600) {
                state.cog = rawCog / 10.0;
            }

            int rawHeading = extractBits(data, 128, 9);
            if (rawHeading != 511) {
                state.heading = rawHeading;
            }

            notifyListeners(state);
        }
        // Type 5: Static and Voyage Data (Class A)
        else if (msgType == 5 && payloadBits >= 240) {
            state.callsign = extract6BitAscii(data, 70, 42).trim();
            state.vesselName = extract6BitAscii(data, 112, 120).trim();
            int shipTypeVal = extractBits(data, 232, 8);
            state.shipType = "Type " + shipTypeVal;
            notifyListeners(state);
        }
        // Type 18: Standard Class B Position Report
        else if (msgType == 18 && payloadBits >= 133) {
            int rawSog = extractBits(data, 46, 10);
            if (rawSog != 1023) state.sog = rawSog / 10.0;

            state.positionAccuracy = (extractBits(data, 56, 1) == 1);

            int rawLon = extractSignedBits(data, 57, 28);
            int rawLat = extractSignedBits(data, 85, 27);
            if (rawLon != 0x6791AC0 && rawLat != 0x3412140) {
                double lon = rawLon / 600000.0;
                double lat = rawLat / 600000.0;
                if (lat >= -90.0 && lat <= 90.0 && lon >= -180.0 && lon <= 180.0) {
                    state.lat = Math.round(lat * 100000.0) / 100000.0;
                    state.lon = Math.round(lon * 100000.0) / 100000.0;
                }
            }

            int rawCog = extractBits(data, 112, 12);
            if (rawCog != 3600) state.cog = rawCog / 10.0;

            int rawHeading = extractBits(data, 124, 9);
            if (rawHeading != 511) state.heading = rawHeading;

            notifyListeners(state);
        }
        // Type 19: Extended Class B Position Report
        else if (msgType == 19 && payloadBits >= 263) {
            int rawSog = extractBits(data, 46, 10);
            if (rawSog != 1023) state.sog = rawSog / 10.0;

            state.positionAccuracy = (extractBits(data, 56, 1) == 1);

            int rawLon = extractSignedBits(data, 57, 28);
            int rawLat = extractSignedBits(data, 85, 27);
            if (rawLon != 0x6791AC0 && rawLat != 0x3412140) {
                double lon = rawLon / 600000.0;
                double lat = rawLat / 600000.0;
                if (lat >= -90.0 && lat <= 90.0 && lon >= -180.0 && lon <= 180.0) {
                    state.lat = Math.round(lat * 100000.0) / 100000.0;
                    state.lon = Math.round(lon * 100000.0) / 100000.0;
                }
            }

            int rawCog = extractBits(data, 112, 12);
            if (rawCog != 3600) state.cog = rawCog / 10.0;

            state.vesselName = extract6BitAscii(data, 143, 120).trim();
            notifyListeners(state);
        }
        // Type 4: Base Station Report (shore station)
        else if (msgType == 4 && payloadBits >= 168) {
            state.shipType = "Base Station";
            state.navStatus = "Not defined";
            state.positionAccuracy = (extractBits(data, 78, 1) == 1);
            setPosition(state, data, 79, 107);
            notifyListeners(state);
        }
        // Type 21: Aid-to-Navigation Report (buoys, lights, virtual marks)
        else if (msgType == 21 && payloadBits >= 272) {
            int atonType = extractBits(data, 38, 5);
            String name = extract6BitAscii(data, 43, 120);
            // Names longer than 20 characters continue in the optional extension field
            int extBits = Math.min(payloadBits - 272, 84) / 6 * 6;
            if (extBits > 0) {
                name += extract6BitAscii(data, 272, extBits);
            }
            state.vesselName = name.trim();
            state.positionAccuracy = (extractBits(data, 163, 1) == 1);
            setPosition(state, data, 164, 192);
            boolean virtual = extractBits(data, 269, 1) == 1;
            state.shipType = (virtual ? "Virtual Aid to Navigation: " : "Aid to Navigation: ") + ATON_TYPE_STRINGS[atonType];
            state.navStatus = "Not defined";
            notifyListeners(state);
        }
        // Type 24: Class B Static Data (part A = name, part B = ship type and callsign)
        else if (msgType == 24 && payloadBits >= 160) {
            int part = extractBits(data, 38, 2);
            if (part == 0) {
                state.vesselName = extract6BitAscii(data, 40, 120).trim();
                notifyListeners(state);
            } else if (part == 1 && payloadBits >= 132) {
                state.shipType = "Type " + extractBits(data, 40, 8);
                state.callsign = extract6BitAscii(data, 90, 42).trim();
                notifyListeners(state);
            }
        }
    }

    /** Decodes a 28-bit lon / 27-bit lat pair (1/10000 min) unless it holds the "not available" codes */
    private static void setPosition(VesselState state, byte[] data, int lonBit, int latBit) {
        int rawLon = extractSignedBits(data, lonBit, 28);
        int rawLat = extractSignedBits(data, latBit, 27);
        if (rawLon != 0x6791AC0 && rawLat != 0x3412140) {
            double lon = rawLon / 600000.0;
            double lat = rawLat / 600000.0;
            if (lat >= -90.0 && lat <= 90.0 && lon >= -180.0 && lon <= 180.0) {
                state.lat = Math.round(lat * 100000.0) / 100000.0;
                state.lon = Math.round(lon * 100000.0) / 100000.0;
            }
        }
    }

    private static int extractBits(byte[] data, int startBit, int numBits) {
        int result = 0;
        for (int i = 0; i < numBits; i++) {
            int bitIdx = startBit + i;
            int bytePos = bitIdx / 8;
            int bitOffset = 7 - (bitIdx % 8);
            int bit = (data[bytePos] >> bitOffset) & 1;
            result = (result << 1) | bit;
        }
        return result;
    }

    private static long extractBitsLong(byte[] data, int startBit, int numBits) {
        long result = 0;
        for (int i = 0; i < numBits; i++) {
            int bitIdx = startBit + i;
            int bytePos = bitIdx / 8;
            int bitOffset = 7 - (bitIdx % 8);
            int bit = (data[bytePos] >> bitOffset) & 1;
            result = (result << 1) | bit;
        }
        return result;
    }

    private static int extractSignedBits(byte[] data, int startBit, int numBits) {
        int val = extractBits(data, startBit, numBits);
        if ((val & (1 << (numBits - 1))) != 0) {
            val |= ~((1 << numBits) - 1);
        }
        return val;
    }

    private static String extract6BitAscii(byte[] data, int startBit, int totalBits) {
        int numChars = totalBits / 6;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < numChars; i++) {
            int val = extractBits(data, startBit + i * 6, 6);
            if (val == 0) {
                break; // '@' marks the end of the text (padding)
            }
            if (val < 32) {
                sb.append((char) (val + 64));
            } else if (val < 64) {
                sb.append((char) val);
            }
        }
        return sb.toString();
    }

    private void notifyListeners(VesselState state) {
        for (AisListener l : listeners) {
            try {
                l.onVesselUpdate(state);
            } catch (Exception e) {
                log.trace("Error dispatching AIS update: {}", e.getMessage());
            }
        }
    }
}
