package dev.liepod.app.emu;

import android.view.Surface;

interface IEmuService {
    int configureAndStart(String configJson);
    void attachSurface(in Surface surface);
    void detachSurface();
    int pause();
    int resume();
    void wheelScroll(int deltaTicks);
    void buttonEvent(int buttonId, boolean pressed);
    void setHold(boolean locked);
    String resetOverlay(String basePath, String overlayPath, boolean sha1Off);
    String drainLogs();
    void shutdownAndKill();
}
