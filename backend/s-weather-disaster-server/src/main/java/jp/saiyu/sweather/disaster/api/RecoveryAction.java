package jp.saiyu.sweather.disaster.api;

public enum RecoveryAction {
    none,
    retry,
    fetchInstallation,
    restartPrepare,
    replaceCursor,
    updateApp,
    disableLocalRegistration
}
