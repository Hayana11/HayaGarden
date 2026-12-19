package xyz.lovestyle.home.canary;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.*;
import android.bluetooth.le.*;
import android.os.*;
import com.getcapacitor.*;
import com.getcapacitor.annotation.*;
import java.util.UUID;

// FUNF SOSEXY frame format: https://github.com/51enuxu/sosexy-ble-control
@CapacitorPlugin(name="ElpisDevice", permissions={
    @Permission(alias="nearby", strings={Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT})
})
@SuppressLint("MissingPermission")
public class ElpisDevice extends Plugin {
    private final Handler ui = new Handler(Looper.getMainLooper());
    private BluetoothLeScanner scanner;
    private ScanCallback search;
    private BluetoothGatt link;
    private BluetoothGattCharacteristic out;
    private boolean writing, closing, ready, paused;
    private int zero, active;
    private final Runnable timeout = () -> fail("连接或写入超时");
    private final Runnable autoStop = () -> stop(false);

    // Waveforms adapted from Cu & Lunedì, https://github.com/29-Cu/succhia
    // CC BY-NC 4.0, https://creativecommons.org/licenses/by-nc/4.0/
    // Android elapsed time, finite runs and per-write acknowledgements.
    static final class Track {
        final int channel;
        int low, period, confirmed, peak, duration, mode, sent, seconds;
        long start;
        int revision;
        boolean delivered;
        String receipt = "";
        String description = "";
        Track(int channel) { this.channel = channel; }

        void begin(int level, int ms, int pattern, int floor, int cycle, long now) {
            low = floor;
            period = cycle;
            revision++;
            delivered = false;
            description = new String[]{"恒定","波浪","脉冲","渐强"}[pattern] + (pattern == 0 ? "" : floor + "–") + level + " · " + ms / 1000 + "秒";
            receipt = description + "待回执";
            sent = -1; // A new program needs its own first write even at the same level.
            peak = level;
            duration = ms;
            mode = pattern;
            start = now;
            seconds = (ms + 999) / 1000;
        }

        int value(long now) {
            long elapsed = (now - start);
            if (elapsed >= duration) return 0;
            double phase = ((elapsed / 250 * 250) % period) / (double)period;
            switch (mode) {
                case 1: return low + (int)Math.round((peak-low) * (1-Math.cos(2*Math.PI*phase)) / 2);
                case 2: return phase < 0.5 ? peak : low;
                case 3: return low + (int)Math.round((peak-low)*phase);
                default: return peak;
            }
        }
    }
    private final Track vibration = new Track(1), suction = new Track(7), ems = new Track(3);
    private final Track[] tracks = {vibration, suction, ems};
    private final Runnable tick = this::advance;
    private int lastChannel;
    private Track inFlight;
    private int writeRevision, writeLevel;

    private void clearTracks() {
        ui.removeCallbacks(tick);
        for (Track t : tracks) t.duration = t.sent = t.seconds = t.confirmed = 0;
    }

    private void showTracks() {
        status("busy", ems.seconds + vibration.seconds + suction.seconds == 0 ? "正在停止" : "节奏运行中");
    }

    // The next write always uses current time, never a backlog of old samples.
    private void advance() {
        ui.removeCallbacks(tick);
        long now = SystemClock.elapsedRealtime();
        int delay = 250;
        boolean changed = false;
        Track next = null;
        for (int i=0; i<tracks.length; i++) {
            Track t = tracks[(lastChannel+i)%tracks.length];
            if (t.duration == 0) continue;
            long left = Math.max(0, t.start + t.duration - now);
            int seconds = (int)((left + 999) / 1000);
            if (t.seconds != seconds) changed = true;
            t.seconds = seconds;
            if (left > 0) delay = Math.min(delay, (int)left);
            if (left == 0 && t.sent == 0 && !writing) {
                t.duration = 0;
                t.receipt = t.description + (t.delivered ? "已送达，已归零" : "未确认启动，已归零");
                changed = true;
                continue;
            }
            if (t.value(now) != t.sent && (next == null || left == 0)) next = t;
        }
        if (ems.duration == 0 && vibration.duration == 0 && suction.duration == 0) {
            active = 0;
            ready = true;
            status("ready","已连接 · 节奏已停止");
            return;
        }
        if (changed) showTracks();
        ui.postDelayed(tick, delay);
        if (writing || next == null) return;
        next.sent = next.value(now);
        lastChannel = next == vibration ? 1 : next == suction ? 2 : 0;
        active = next.channel;
        write(next.channel, next.sent);
    }

    @PluginMethod public void pattern(PluginCall call) {
        int channel = call.getInt("channel", 0);
        int level = call.getInt("level", 0);
        int seconds = call.getInt("seconds", 0);
        int mode = call.getInt("mode", 0);
        int low = call.getInt("low", 0);
        int period = call.getInt("period", mode == 2 ? 1600 : mode == 3 ? 8000 : 4000);
        boolean takeover = call.getBoolean("takeover", false);
        ui.post(() -> {
            Track t = channel == 1 ? vibration : channel == 7 ? suction : ems;
            if (paused || !onDevicePage() || out == null || zero != 0 || closing ||
                    (!ready && ems.duration == 0 && vibration.duration == 0 && suction.duration == 0) ||
                    (channel != 1 && channel != 7 && channel != 3) || low < 0 || low > level || period < 500 || period > 60000 || level < 0 || level > 100 ||
                    mode < 0 || mode > 3 || (level > 0 && (seconds < 1 || seconds > 60))) {
                call.reject("设备未就绪或节奏参数无效"); return;
            }
            if (level == 0) {
                if (t.duration == 0) { call.resolve(); return; }
                t.receipt = "停止待回执";
                t.start = 0;
                t.duration = 1;
            } else {
                long now = SystemClock.elapsedRealtime();
                int ms = seconds * 1000;
                if (takeover) {
                    ms = (int)(t.start + t.duration - now);
                    if (ms <= 0) { call.reject("本路已结束"); return; }
                }
                ready = false;
                t.begin(level, ms, mode, low, period, now);
            }
            showTracks();
            advance();
            call.resolve();
        });
    }

    private void status(String phase, String message) {
        JSObject state = new JSObject();
        state.put("vibration", vibration.seconds);
        state.put("suction", suction.seconds);
        state.put("vibrationReceipt", vibration.receipt);
        state.put("suctionReceipt", suction.receipt);
        state.put("ems", ems.seconds);
        state.put("emsReceipt", ems.receipt);
        JSObject levels = new JSObject();
        for (Track t : tracks) levels.put(String.valueOf(t.channel), t.confirmed);
        state.put("levels", levels);
        state.put("phase", phase);
        state.put("message", message);
        notifyListeners("status", state);
    }

    private void stopScan() {
        if (search != null) {
            try { scanner.stopScan(search); }
            catch (SecurityException | IllegalStateException ignored) { /* Bluetooth already unavailable */ }
            search = null;
        }
    }

    private final Runnable heartbeat = new Runnable() {
        public void run() {
            if (paused || closing || out == null) return;
            if (ready && !writing) write(1, 0);
            ui.postDelayed(this, 10000);
        }
    };

    private void fail(String reason) {
        BluetoothDevice retry = ready && active == 0 && !closing && !paused && link != null
            && onDevicePage() ? link.getDevice() : null;
        bridge.getWebView().setKeepScreenOn(false);
        ui.removeCallbacks(heartbeat);
        ui.removeCallbacks(timeout);
        ui.removeCallbacks(autoStop);
        for (Track t : tracks) {
            if (t.duration != 0 || (zero != 0 && !t.receipt.isEmpty())) t.receipt = "连接中断，未确认停止";
        }
        clearTracks();
        zero = 0;
        stopScan();
        BluetoothGatt old = link;
        link = null;
        out = null;
        writing = closing = ready = false;
        if (old != null) {
            try { old.close(); } catch (SecurityException ignored) { /* permission revoked */ }
        }
        status(active != 0 ? "warning" : "idle", active != 0
            ? reason + "，未确认停止，请立即用设备按键关机" : reason);
        active = 0;
        if (retry != null) {
            status("connecting","空闲连接断开，正在重连");
            ui.postDelayed(timeout, 18000);
            try {
                link = retry.connectGatt(getContext(), false, callbacks, BluetoothDevice.TRANSPORT_LE,
                    BluetoothDevice.PHY_LE_1M_MASK, ui);
            } catch (SecurityException e) { fail("蓝牙权限已移除"); }
        }
    }

    private boolean onDevicePage() {
        String page = bridge.getWebView().getUrl();
        if (page == null) return false;
        android.net.Uri url = android.net.Uri.parse(page);
        return "https://love-style.xyz".equals(url.getScheme() + "://" + url.getAuthority())
            && "/dash/chat".equals(url.getPath());
    }

    @PluginMethod public void connect(PluginCall call) {
        if (Build.VERSION.SDK_INT < 31) {
            call.reject("需要安卓 12 或更新版本");
        } else if (getPermissionState("nearby") != PermissionState.GRANTED) {
            requestPermissionForAlias("nearby", call, "scan");
        } else scan(call);
    }

    @PermissionCallback private void scan(PluginCall call) {
        if (getPermissionState("nearby") != PermissionState.GRANTED) {
            call.reject("未允许访问附近设备");
            return;
        }
        ui.post(() -> {
            call.resolve();
            if (paused || !onDevicePage() || link != null || search != null) return;
            try {
                BluetoothAdapter adapter = getContext().getSystemService(BluetoothManager.class).getAdapter();
                scanner = adapter == null ? null : adapter.getBluetoothLeScanner();
                if (scanner == null) { fail("请先打开手机蓝牙"); return; }
                search = new ScanCallback() {
                    @Override public void onScanFailed(int error) {
                        if (search == this) fail("搜索失败 " + error);
                    }
                    @Override public void onScanResult(int type, ScanResult result) {
                        if (search != this) return;
                        stopScan();
                        status("connecting","正在连接 SOSEXY");
                        try {
                            link = result.getDevice().connectGatt(getContext(), false, callbacks,
                                BluetoothDevice.TRANSPORT_LE, BluetoothDevice.PHY_LE_1M_MASK, ui);
                        } catch (SecurityException e) { fail("蓝牙权限已移除"); }
                    }
                };
                status("connecting","正在寻找 SOSEXY");
                ui.postDelayed(timeout, 18000);
                scanner.startScan(java.util.Collections.singletonList(new ScanFilter.Builder()
                    .setDeviceName("SOSEXY").build()), new ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), search);
            } catch (SecurityException | IllegalStateException e) { fail("无法搜索：" + e.getMessage()); }
        });
    }

    private final BluetoothGattCallback callbacks = new BluetoothGattCallback() {
        @Override public void onConnectionStateChange(BluetoothGatt g, int result, int state) {
            if (link != g) return;
            if (result != 0 || state != BluetoothProfile.STATE_CONNECTED) {
                fail("蓝牙已断开 " + result);
                return;
            }
            try { if (!g.discoverServices()) fail("读取服务失败"); }
            catch (SecurityException e) { fail("蓝牙权限已移除"); }
        }
        @Override public void onServicesDiscovered(BluetoothGatt g, int result) {
            if (link != g) return;
            BluetoothGattService svc = g.getService(UUID.fromString("0000ee01-0000-1000-8000-00805f9b34fb"));
            out = svc == null ? null : svc.getCharacteristic(UUID.fromString("0000ee03-0000-1000-8000-00805f9b34fb"));
            if (result != 0 || out == null || (out.getProperties() & BluetoothGattCharacteristic.PROPERTY_WRITE) == 0) {
                fail("设备不支持带回执的 SOSEXY 写入");
                return;
            }
            ems.receipt = vibration.receipt = suction.receipt = "";
            stop(false);
        }
        @Override public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int result) {
            if (link != g || !writing) return;
            ui.removeCallbacks(timeout);
            writing = false;
            if (result != 0) { fail("设备写入失败 " + result); return; }
            if (zero == 0 && inFlight.duration != 0 && inFlight.revision == writeRevision) {
                inFlight.confirmed = writeLevel;
                if (writeLevel > 0 && inFlight.start != 0) {
                    inFlight.delivered = true;
                    inFlight.receipt = inFlight.description + "已送达";
                }
                showTracks();
            }
            if (zero != 0) nextZero();
            else if (ems.duration != 0 || vibration.duration != 0 || suction.duration != 0) advance();
        }
    };

    private void write(int channel, int level) {
        byte[] packet = {1,1,0,2,0,(byte)channel,17,(byte)level,0,(byte)(channel+1),17,1};
        inFlight = channel == 1 ? vibration : channel == 7 ? suction : ems;
        writeRevision = inFlight == null ? 0 : inFlight.revision;
        writeLevel = level;
        writing = true;
        ui.removeCallbacks(timeout);
        ui.postDelayed(timeout, 2500);
        try {
            out.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
            out.setValue(packet);
            if (!link.writeCharacteristic(out)) fail("设备未接受写入");
        } catch (SecurityException | IllegalStateException e) { fail("写入中断：" + e.getMessage()); }
    }

    // One outstanding GATT write. Stop the active channel first, then clear the rest.
    private void nextZero() {
        if (zero > 3) {
            zero = active = 0;
            for (Track t : tracks) {
                if (!t.receipt.isEmpty()) t.receipt = "停止已送达";
            }
            if (closing) { fail("已断开"); return; }
            ready = true;
            status("ready","已连接 · 三路归零指令已送达");
            return;
        }
        int channel = zero == 1 ? 1 : zero == 2 ? 7 : 3;
        zero++;
        if (active != 0) {
            if (channel == active) channel = 1;
            else if (channel == 1) channel = active;
        }
        write(channel, 0);
    }

    private void stop(boolean disconnect) {
        ui.removeCallbacks(autoStop);
        if (out == null) { fail("已断开"); return; }
        for (Track t : tracks) {
            if (!t.receipt.isEmpty()) t.receipt = "停止待回执";
        }
        if (ems.duration > 0) active = 3;
        clearTracks();
        closing |= disconnect;
        ready = false;
        if (zero == 0) zero = 1;
        status("busy","正在归零");
        if (!writing) nextZero();
    }

    @PluginMethod public void pulse(PluginCall call) {
        int channel = call.getInt("channel", 0);
        int level = call.getInt("level", 0);
        ui.post(() -> {
            if (paused || !onDevicePage() || !ready || writing || (channel != 1 && channel != 3 && channel != 7) || level < 1 || level > 100) {
                call.reject("设备未就绪或参数无效"); return;
            }
            ready = false;
            active = channel;
            status("busy","正在发送短脉冲");
            ui.postDelayed(autoStop, channel == 3 ? 300 : 1000);
            write(channel, level);
            call.resolve();
        });
    }

    @PluginMethod public void stop(PluginCall call) {
        ui.post(() -> { stop(false); call.resolve(); });
    }
    @PluginMethod public void disconnect(PluginCall call) {
        ui.post(() -> { stop(true); call.resolve(); });
    }
    @Override protected void handleOnResume() { paused = false; }
    @Override protected void handleOnPause() {
        paused = true;
        if (search != null || link != null) stop(true);
    }
    @Override protected void handleOnDestroy() {
        if (link != null || search != null) stop(true);
    }
}
