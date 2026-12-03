/***************************** BEGIN LICENSE BLOCK ***************************
 The contents of this file are subject to the Mozilla Public License, v. 2.0.
 If a copy of the MPL was not distributed with this file, You can obtain one
 at http://mozilla.org/MPL/2.0/.

 Software distributed under the License is distributed on an "AS IS" basis,
 WITHOUT WARRANTY OF ANY KIND, either express or implied. See the License
 for the specific language governing rights and limitations under the License.

 Copyright (C) 2020-2026 Botts Innovative Research, Inc. All Rights Reserved.
 ******************************* END LICENSE BLOCK ***************************/

import org.junit.Test;
import org.sensorhub.impl.sensor.rtlsdr.dsp.AisDecoder;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.Assert.*;

/**
 * End-to-end AIS decoder test: a known AIS message is encoded the way a transponder sends it
 * (HDLC framing, X.25 CRC, LSB-first octets, bit stuffing, NRZI, GMSK at 9600 bd / +-2.4 kHz),
 * mixed onto an AIS channel and quantized to RTL-SDR 8-bit I/Q, then fed to the decoder.
 * <p>
 * The encoder here is written independently from the decoder, from the AIS/HDLC rules,
 * so the test catches bit-order and framing mistakes that a decoder-only test cannot.
 */
public class TestAisDecoder {

    private static final int FS = 2_048_000;        // a wideband rate
    private static final int FS_AIS = 288_000;      // the driver's AIS mode sample rate
    private static final double BAUD = 9600.0;
    private static final double DEVIATION_HZ = 2400.0;

    // Type 1 position report, from the gpsd AIVDM documentation:
    // MMSI 477553000, status 5 (Moored), SOG 0.0, lon -122.345832, lat 47.582833, COG 51.0, HDG 181
    private static final String TYPE1_PAYLOAD = "177KQJ5000G?tO`K>RA1wUbN0TKH";


    @Test
    public void testCrcMatchesX25CheckValue() {
        // Standard CRC-16/X-25 check value
        assertEquals(0x906E, crcX25("123456789".getBytes()));
    }


    @Test
    public void testDecodesChannelA() {
        assertDecodesType1(-25_000, 0, 1);
    }


    @Test
    public void testDecodesChannelB() {
        assertDecodesType1(+25_000, 0, 2);
    }


    @Test
    public void testDecodesWithTuningOffset() {
        // ~3 kHz offset: larger than the 2.4 kHz deviation, i.e. an uncalibrated dongle
        assertDecodesType1(-25_000, 3_000, 3);
        assertDecodesType1(+25_000, -3_000, 4);
    }


    @Test
    public void testDecodesAtAisModeSampleRate() {
        assertDecodesType1(-25_000, 0, 5, FS_AIS);
        assertDecodesType1(+25_000, 0, 6, FS_AIS);
        assertDecodesType1(-25_000, 3_000, 7, FS_AIS);
        assertDecodesType1(+25_000, -3_000, 8, FS_AIS);
    }


    @Test
    public void testNoiseProducesNoVessels() {
        AisDecoder decoder = new AisDecoder();
        List<AisDecoder.VesselState> got = new ArrayList<>();
        decoder.addListener(got::add);

        Random rnd = new Random(5);
        byte[] noise = new byte[FS]; // 0.5 s of noise
        for (int i = 0; i < noise.length; i++) {
            noise[i] = (byte) clamp(127.5 + rnd.nextGaussian() * 20.0);
        }
        decoder.processSamples(noise, noise.length, FS);
        assertTrue("noise must not pass the CRC", got.isEmpty());
    }


    private void assertDecodesType1(double channelOffsetHz, double tuningOffsetHz, long seed) {
        assertDecodesType1(channelOffsetHz, tuningOffsetHz, seed, FS);
    }

    private void assertDecodesType1(double channelOffsetHz, double tuningOffsetHz, long seed, int fs) {
        AisDecoder decoder = new AisDecoder();
        List<AisDecoder.VesselState> got = new ArrayList<>();
        decoder.addListener(got::add);

        byte[] iq = modulate(buildFrameBits(TYPE1_PAYLOAD), channelOffsetHz + tuningOffsetHz, seed, fs);

        // Feed in USB-sized chunks to exercise state carried across buffers
        int chunk = 262_144;
        for (int off = 0; off < iq.length; off += chunk) {
            int len = Math.min(chunk, iq.length - off);
            byte[] buf = new byte[len];
            System.arraycopy(iq, off, buf, 0, len);
            decoder.processSamples(buf, len, fs);
        }

        String where = "channel " + channelOffsetHz + " Hz, tuning offset " + tuningOffsetHz + " Hz, " + fs + " S/s";
        assertFalse("no AIS message decoded (" + where + ")", got.isEmpty());
        AisDecoder.VesselState v = got.get(got.size() - 1);
        assertEquals(where, 477553000L, v.mmsi);
        assertEquals(where, 1, v.messageId);
        assertEquals(where, "Moored", v.navStatus);
        assertEquals(where, 0.0, v.sog, 1e-9);
        assertEquals(where, 47.582833, v.lat, 1e-4);
        assertEquals(where, -122.345832, v.lon, 1e-4);
        assertEquals(where, 51.0, v.cog, 1e-9);
        assertEquals(where, 181.0, v.heading, 1e-9);
    }


    // ---------------------------------------------------------------- encoder

    /** 6-bit armored payload -> message bits (MSB first per character) */
    private static boolean[] payloadBits(String armored) {
        boolean[] bits = new boolean[armored.length() * 6];
        for (int i = 0; i < armored.length(); i++) {
            int v = armored.charAt(i) - 48;
            if (v > 40) v -= 8;
            for (int b = 0; b < 6; b++) {
                bits[i * 6 + b] = ((v >> (5 - b)) & 1) == 1;
            }
        }
        return bits;
    }

    /** CRC-16/X-25 (HDLC FCS): reflected 0x1021, init 0xFFFF, final complement */
    private static int crcX25(byte[] data) {
        int crc = 0xFFFF;
        for (byte d : data) {
            crc ^= (d & 0xFF);
            for (int i = 0; i < 8; i++) {
                crc = (crc & 1) != 0 ? (crc >>> 1) ^ 0x8408 : crc >>> 1;
            }
        }
        return (~crc) & 0xFFFF;
    }

    /** Full on-air bit sequence (before NRZI): preamble, flag, stuffed data + FCS, flag */
    private static List<Boolean> buildFrameBits(String armored) {
        boolean[] msg = payloadBits(armored);
        int nBytes = msg.length / 8;
        byte[] octets = new byte[nBytes + 2];
        for (int i = 0; i < nBytes; i++) {
            int v = 0;
            for (int b = 0; b < 8; b++) {
                v = (v << 1) | (msg[i * 8 + b] ? 1 : 0); // message bits are MSB first within an octet
            }
            octets[i] = (byte) v;
        }
        byte[] payload = new byte[nBytes];
        System.arraycopy(octets, 0, payload, 0, nBytes);
        int fcs = crcX25(payload);
        octets[nBytes] = (byte) (fcs & 0xFF);          // FCS low byte first
        octets[nBytes + 1] = (byte) ((fcs >> 8) & 0xFF);

        // Octets go on air least-significant bit first, then bit stuffing
        List<Boolean> data = new ArrayList<>();
        int ones = 0;
        for (byte o : octets) {
            for (int b = 0; b < 8; b++) {
                boolean bit = ((o >> b) & 1) == 1;
                data.add(bit);
                if (bit) {
                    if (++ones == 5) {
                        data.add(false);
                        ones = 0;
                    }
                } else {
                    ones = 0;
                }
            }
        }

        List<Boolean> frame = new ArrayList<>();
        for (int i = 0; i < 24; i++) frame.add(i % 2 == 1); // training sequence 0101...
        addFlag(frame);
        frame.addAll(data);
        addFlag(frame);
        for (int i = 0; i < 8; i++) frame.add(false);       // ramp-down
        return frame;
    }

    private static void addFlag(List<Boolean> bits) {
        bits.add(false);
        for (int i = 0; i < 6; i++) bits.add(true);
        bits.add(false);
    }

    /** NRZI + GMSK-like FSK at the given offset from the tuned center, as RTL-SDR 8-bit I/Q */
    private static byte[] modulate(List<Boolean> bits, double offsetHz, long seed, int fs) {
        // NRZI: 0 = transition, 1 = no transition
        double[] sym = new double[bits.size()];
        boolean level = false;
        for (int i = 0; i < sym.length; i++) {
            if (!bits.get(i)) level = !level;
            sym[i] = level ? 1.0 : -1.0;
        }

        int lead = fs / 50, tail = fs / 50;   // 20 ms of noise before and after the burst
        int burst = (int) Math.ceil(sym.length * fs / BAUD);
        int n = lead + burst + tail;
        byte[] iq = new byte[n * 2];

        // Smooth symbol transitions over ~0.4 symbol (approximates the Gaussian BT=0.4 filter)
        int smooth = (int) (0.4 * fs / BAUD);
        double[] freq = new double[burst];
        for (int i = 0; i < burst; i++) {
            freq[i] = sym[Math.min(sym.length - 1, (int) (i * BAUD / fs))];
        }
        double[] smoothed = new double[burst];
        double acc = 0;
        for (int i = 0; i < burst; i++) {
            acc += freq[i];
            if (i >= smooth) acc -= freq[i - smooth];
            smoothed[i] = acc / Math.min(i + 1, smooth);
        }

        Random rnd = new Random(seed);
        double phase = 0;
        for (int i = 0; i < n; i++) {
            double re = 0, im = 0;
            int k = i - lead;
            if (k >= 0 && k < burst) {
                phase += 2 * Math.PI * (offsetHz + DEVIATION_HZ * smoothed[k]) / fs;
                re = 0.4 * Math.cos(phase);
                im = 0.4 * Math.sin(phase);
            }
            re += rnd.nextGaussian() * 0.03;
            im += rnd.nextGaussian() * 0.03;
            iq[2 * i] = (byte) clamp(127.5 + 127.5 * re);
            iq[2 * i + 1] = (byte) clamp(127.5 + 127.5 * im);
        }
        return iq;
    }

    private static int clamp(double v) {
        return (int) Math.max(0, Math.min(255, Math.round(v)));
    }
}
