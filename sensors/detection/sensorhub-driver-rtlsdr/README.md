# RTL-SDR Receiver Driver

This driver integrates the **RTL-SDR** (RTL2832U-based software-defined radio) receiver into OpenSensorHub. It provides direct native control, high-performance in-line spectral processing, integrated software demodulators (AM, NFM, WFM, USB, LSB, CW) with browser-based Web Audio streaming, a fast wideband sweep survey engine, ADS-B (1090 MHz) & AIS (162 MHz) decoders, and an interactive real-time RF Spectrum Analyzer & Waterfall Spectrogram inside the OpenSensorHub Admin UI.

---

## Supported Hardware

Compatible with any USB receiver based on the **Realtek RTL2832U** controller chip combined with common tuners:
- **RTL-SDR Blog V3 and V4**
- **Nooelec NESDR** (SMArt, SMArTee, Nano)
- **Generic RTL2832U dongles** (with Rafael Micro R820T, R820T2, R828D, Elonics E4000, or Fitipower FC0012/FC0013 tuners)

Typical tuning range: **24 MHz – 1766 MHz** (or 0.5 MHz – 24 MHz in Direct Sampling HF mode).

---

## Pre-Flight Checklist (Do This Before Starting)

To avoid driver binding or device lockup issues, review this checklist before running OpenSensorHub:

### Windows Checklist
- [ ] **Physical Connection**: Plug the RTL-SDR dongle directly into a USB 2.0 or 3.0 port (avoid unpowered USB hubs).
- [ ] **Zadig WinUSB Driver Installed**: Windows default DVB-T driver **must** be replaced with **WinUSB** on **Interface 0** (see [Windows Setup](#windows-setup) below).
- [ ] **Close Conflicting SDR Apps**: Make sure SDR#, SDRangel, CubicSDR, or HDSDR are closed so they do not hold an exclusive lock on the USB device.
- [ ] **JVM Architecture**: Ensure you are running a 64-bit Java runtime (the bundled native DLLs are 64-bit `win32-x86-64`).

### Linux & Docker Checklist
- [ ] **Kernel DVB Driver Blacklisted**: Default `dvb_usb_rtl28xxu` kernel driver must be blacklisted, or it will claim the dongle as a digital TV tuner (see [Linux Setup](#linux--raspberry-pi-setup)).
- [ ] **`udev` Rules Installed**: Permissions must allow non-root users read/write access to the USB device.
- [ ] **Packages Installed**: Install `librtlsdr-dev` (or `librtlsdr0`) and `libusb-1.0-0-dev`.
- [ ] **Docker Privileges**: When running inside Docker, pass the USB device to the container using `--privileged -v /dev/bus/usb:/dev/bus/usb`.

---

## Installation & Environment Setup

Because the driver communicates directly with USB hardware via native C libraries, two components are required on the host system:
1. **USB Driver**: The generic WinUSB driver (Windows) or `udev` rules (Linux).
2. **Native Shared Library**: Bundled in the JAR for Windows 64-bit; system package `librtlsdr.so` (Linux).

> **Note: the bundled native libraries are Windows-only.** The JAR contains 64-bit Windows builds of
> `rtlsdr.dll` (osmocom rtl-sdr v0.5.3) and `libusb-1.0.dll` (1.0.20) only. On **Linux, Raspberry Pi / ARM,
> and macOS** nothing is bundled: install `librtlsdr` from the system package manager (see
> [Linux Setup](#linux--raspberry-pi-setup); on macOS, e.g. `brew install librtlsdr`, untested) so it can be
> found on the system library path. 32-bit Windows is not supported by the bundled DLLs.

---

### Windows Setup

#### Step 1: Install WinUSB Driver using Zadig
By default, Windows installs digital TV (DVB-T) drivers for RTL2832U dongles. You must replace this with the generic **WinUSB** driver:
1. Plug your RTL-SDR dongle into a USB port.
2. Download and run **Zadig** (free, open-source) from [https://zadig.akeo.ie/](https://zadig.akeo.ie/).
3. In Zadig, click **Options** → check **List All Devices**.
4. In the dropdown, select your RTL-SDR device. It will typically be named:
   - `Bulk-In, Interface (Interface 0)`
   - `RTL2838UHIDIR (Interface 0)`
   - `NESDR SMArt v5 (Interface 0)` / `Blog V4 (Interface 0)`
   > **IMPORTANT:** If two interfaces appear, always pick **Interface 0**. Do not modify Interface 1 (the IR remote sensor).
5. For the target driver, select **WinUSB** (with the green arrow pointing to it).
6. Click **Install Driver** (or **Replace Driver**). Wait for the confirmation prompt.

#### Step 2: Native Libraries (`rtlsdr.dll` and `libusb-1.0.dll`)
- **Bundled in the JAR (Zero-Dependency Default):**
  Pre-compiled 64-bit Windows DLLs (`rtlsdr.dll` and `libusb-1.0.dll`) are packaged directly inside the driver JAR under `win32-x86-64/`. The driver automatically extracts and preloads them at startup. **No external DLL installation or PATH configuration is required on 64-bit Windows systems!**
- **External Fallbacks (Optional):**
  If custom or external binaries are desired, the driver also scans:
  - `C:\Program Files\CubicSDR`
  - `C:\Program Files\PothosSDR\bin`
  - `C:\rtl-sdr`
  - System `PATH` or `-Djava.library.path`

#### Step 3: Windows PowerShell Verification
Run these commands in PowerShell to verify your USB setup before launching OpenSensorHub:

1. **Verify USB Detection & Hardware ID (`VID 0BDA`, `PID 2838`):**
   ```powershell
   Get-PnpDevice -PresentOnly | Where-Object { $_.FriendlyName -match "RTL|Bulk-In|NESDR|Blog" -or ($_.HardwareID -match "VID_0BDA&PID_2838") } | Select-Object FriendlyName, Status, Class, InstanceId
   ```
   *Expected output: `Status` should report `OK`.*

2. **Verify WinUSB Driver Binding on Interface 0:**
   ```powershell
   Get-PnpDevice -PresentOnly | Where-Object { $_.HardwareID -match "VID_0BDA&PID_2838" } | Get-PnpDeviceProperty -KeyName "DEVPKEY_Device_Service" | Select-Object InstanceId, Data
   ```
   *Expected output: `Data` should report `WinUSB`.*

3. **Hardware Health Check (`rtl_test` optional):**
   If you have `rtl_test` installed (e.g. from Osmocom tools or CubicSDR):
   ```powershell
   rtl_test -t
   ```
   *Expected output: Reports tuner chip (e.g. `Found Rafael Micro R820T tuner`), supported gains, and 0 dropped samples.*

---

### Linux & Raspberry Pi Setup

#### 1. Install Required Packages
On Debian, Ubuntu, or Raspberry Pi OS:
```bash
sudo apt update
sudo apt install -y rtl-sdr librtlsdr-dev libusb-1.0-0-dev
```
On Alpine Linux (lightweight container base):
```bash
apk add --no-cache librtlsdr libusb
```

#### 2. Prevent Kernel DVB Driver Conflict (Blacklist)
Linux automatically loads the digital TV kernel module (`dvb_usb_rtl28xxu`) when an RTL2832U dongle is detected. This locks the USB endpoint and causes `LIBUSB_ERROR_BUSY (error -6)`. Blacklist it:
```bash
echo -e "blacklist dvb_usb_rtl28xxu\nblacklist rtl2832\nblacklist rtl2830" | sudo tee /etc/modprobe.d/nortlsdr.conf
sudo rmmod dvb_usb_rtl28xxu 2>/dev/null || true
```

#### 3. Grant USB Permissions (`udev` Rules)
Allow non-root users (and container processes) read/write access to the USB device:
```bash
echo 'SUBSYSTEM=="usb", ATTRS{idVendor}=="0bda", ATTRS{idProduct}=="2838", MODE="0666", GROUP="plugdev"' | sudo tee /etc/udev/rules.d/20-rtlsdr.rules
sudo udevadm control --reload-rules
sudo udevadm trigger
```

#### 4. Verification
```bash
lsusb -d 0bda:2838
rtl_test -t
```
*Expected output: Lists the tuner type and confirms sample reception.*

---

---

### Docker Container Guidelines

When running OpenSensorHub with the RTL-SDR driver inside a Docker container:

#### A. Linux Docker (Native Host)

1. **Host Preparation**:
   The Linux host must have the kernel blacklist and `udev` rules applied as described above so the host kernel does not claim the USB dongle.
2. **Docker CLI Launch**:
   Pass the USB device hierarchy to the container:
   ```bash
   docker run -d \
     --name sensorhub-rtlsdr \
     --privileged \
     -v /dev/bus/usb:/dev/bus/usb \
     -p 8181:8181 \
     -v /path/to/recordings:/app/recordings \
     sensorhub:latest
   ```
   *(Or specify `--device /dev/bus/usb/<bus>/<dev>` if you prefer targeted device mapping instead of `--privileged`.)*

#### B. Docker Desktop on Windows (WSL 2 Backend)

Docker Desktop on Windows runs Linux containers inside a virtualized WSL 2 environment. By default, Hyper-V/WSL 2 does **not** forward host USB devices into Linux containers unless USB/IP passthrough is configured:

1. **Install `usbipd-win` on Windows Host**:
   Install Microsoft's official USB/IP passthrough tool via Windows Terminal (PowerShell as Administrator) or winget:
   ```powershell
   winget install --interactive --exact dorssel.usbipd-win
   ```
2. **Attach the RTL-SDR Dongle to WSL 2**:
   - List connected USB devices to find the RTL-SDR bus ID:
     ```powershell
     usbipd list
     ```
     *(Look for `Realtek Semiconductor Corp.` or `RTL2838UHIDIR` / `0bda:2838`, e.g. `BUSID 2-3`)*
   - Share and attach the device to WSL 2:
     ```powershell
     usbipd bind --busid <BUSID>
     usbipd attach --wsl --busid <BUSID>
     ```
   *(To auto-attach whenever plugged in, use `usbipd attach --wsl --busid <BUSID> --auto-attach`.)*
3. **Verify Inside WSL 2**:
   Open your WSL 2 terminal (e.g. `wsl`) and confirm the device is visible:
   ```bash
   lsusb -d 0bda:2838
   ```
4. **Run the Container in Docker Desktop**:
   Launch the container through Docker Desktop CLI or Docker Compose with the USB volume mounted:
   ```bash
   docker run -d \
     --name sensorhub-rtlsdr \
     --privileged \
     -v /dev/bus/usb:/dev/bus/usb \
     -p 8181:8181 \
     sensorhub:latest
   ```

#### C. Docker Compose Example (`docker-compose.yml`)

```yaml
version: "3.8"

services:
  sensorhub:
    image: sensorhub:latest
    container_name: sensorhub-rtlsdr
    privileged: true
    restart: unless-stopped
    ports:
      - "8181:8181"
    volumes:
      - /dev/bus/usb:/dev/bus/usb
      - ./recordings:/app/recordings
      - ./config:/app/config
```

#### D. General Docker Notes
- **Native Library Search Paths**: The driver automatically checks standard Linux library directories (`/usr/local/lib`, `/usr/lib`, `/usr/lib/x86_64-linux-gnu`, `/usr/lib/aarch64-linux-gnu`, etc.). Simply ensure `librtlsdr` is installed in the container image (`apt install -y librtlsdr-dev` or `apk add librtlsdr`).
- **Persistent Audio Recordings**: If using the in-browser Audio Recording feature, ensure the `recordings` directory is mapped to a persistent host volume if the container is deployed with a read-only root filesystem.

---

## Operating Modes

The driver supports four primary operating modes configured via the `operatingMode` property:

1. **`SPECTRUM_AUDIO` (Stare Mode)**:
   - Real-time continuous stare on a selected center frequency (`sampleRate = 2048000`).
   - In-line audio demodulation with live browser Web Audio playback (WFM, NFM, AM, USB, LSB, CW).
   - High-responsiveness live RF spectrum and waterfall spectrogram.
2. **`SWEEP_SURVEY` (Wideband Sweep Mode)**:
   - High-speed panoramic sweep survey across a 2 to 20 MHz span (in 2 MHz multiples, e.g. 88.0 – 108.0 MHz FM broadcast or 118.0 – 138.0 MHz Airband).
   - Tuner steps across 2.0 MHz hops; 512-point Hann FFT captures 500 clean bins per hop (4.0 kHz resolution).
   - DC spike interpolation and passband edge stitching yield a seamless panoramic composite spectrum.
   - **Click-to-Stare Snap-Back**: Clicking any signal peak in the sweep display immediately snaps the driver back into Stare Mode centered on that station, automatically resuming audio demodulation without USB resets.
3. **`ADSB_RECEIVER`**:
   - 1090 MHz Mode-S / ADS-B aircraft beacon decoder with real-time positional and velocity tracking.
4. **`AIS_RECEIVER`**:
   - Marine AIS decoder: tunes 162.000 MHz at 288 kS/s and receives both channels at once (A 161.975 MHz, B 162.025 MHz).
   - Decodes position reports (types 1-3, 18, 19), static/voyage data (5, 24), base stations (4) and aids to navigation (21).
   - The narrow sample rate keeps strong nearby NOAA weather radio (162.400-162.550 MHz) out of the AIS channels. Tuning errors up to about +-3 kHz (~18 ppm) are tracked automatically.

---

## Module Configuration Properties

| Property | Type | Description | Default |
|---|---|---|---|
| `operatingMode` | Enum | `SPECTRUM_AUDIO`, `SWEEP_SURVEY`, `ADSB_RECEIVER`, `AIS_RECEIVER` | `SPECTRUM_AUDIO` |
| `serialNumber` | String | Dongle serial number (used for dynamic device resolution) | `"rtlsdr001"` |
| `deviceIndex` | int | USB dongle index fallback (0 for first dongle) | `0` |
| `centerFrequency` | double | Stare mode center frequency in MHz | `98.0` |
| `sweepStartFrequency` | double | Wideband sweep survey start frequency in MHz | `88.0` |
| `sweepStopFrequency` | double | Wideband sweep survey stop frequency in MHz (2–20 MHz span) | `108.0` |
| `sweepHopDelayMs` | int | Settling delay after retuning each 2 MHz hop during sweep (ms) | `1` |
| `sweepCycleDelayMs` | int | Delay between successive sweep survey scans (ms) | `1` |
| `sampleRate` | int | Sampling rate in SPS (default: `2048000`) | `2048000` |
| `tunerGain` | double | Manual tuner gain in dB | `20.0` |
| `autoGain` | boolean | Enable automatic tuner gain control | `true` |
| `agcMode` | boolean | Enable RTL2832 digital AGC | `false` |
| `ppmCorrection` | int | Frequency oscillator offset in PPM | `0` |
| `directSampling` | int | Direct HF sampling mode (`0`=Off, `1`=I-branch, `2`=Q-branch) | `0` |
| `audioMode` | Enum | Demodulator mode (`OFF`, `WFM`, `NFM`, `AM`, `USB`, `LSB`, `CW`) | `OFF` |
| `audioVolume` | int | Audio volume percentage (`0` to `100`) | `40` |
| `squelchThreshold`| double | Squelch cutoff threshold in dBFS | `-65.0` |

---

## Troubleshooting

- **`Unable to load library 'rtlsdr': The specified module could not be found.` (Windows)**:
  Windows found `rtlsdr.dll`, but its dependency `libusb-1.0.dll` was missing, or the 64-bit DLL was run against a 32-bit JVM. Ensure 64-bit Java is installed; the bundled JAR DLLs extract and load automatically.
- **`Failed to open RTL-SDR device index 0 (code: -1 or -3)` (Windows)**:
  The WinUSB driver is not bound to the device. Launch Zadig, select **Options** → **List All Devices**, choose your RTL-SDR on **Interface 0**, and install **WinUSB**.
- **`usb_claim_interface error -6` / `Device or resource busy` (Linux / Docker)**:
  The default Linux kernel DVB driver (`dvb_usb_rtl28xxu`) claimed the device. Ensure `/etc/modprobe.d/nortlsdr.conf` blacklists `dvb_usb_rtl28xxu`, run `sudo rmmod dvb_usb_rtl28xxu`, and re-insert the dongle.
- **`Failed to open RTL-SDR device index 0 (code: -5)` (Linux / Docker)**:
  Permission denied on USB device node. Ensure `udev` rules granting `0666` permissions are in place, or add the container `--privileged` flag.
