package com.example.screencastbox;

/**
 * AIDL rozhranie medzi hlavnou aplikáciou a privilegovanou službou Shizuku,
 * ktorá vytvára samostatný virtuálny displej a spúšťa na ňom vybranú aplikáciu.
 */
interface IVirtualCast {
    void startCast(String ip, String componentName, int width, int height, int bitrate);
    void stopCast();
    void sendKeyEvent(int keyCode);
    boolean isRunning();
    void destroy() = 16777114;
}
