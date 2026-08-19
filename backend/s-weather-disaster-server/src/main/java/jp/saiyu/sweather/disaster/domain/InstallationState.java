package jp.saiyu.sweather.disaster.domain;

public enum InstallationState {
    inactive,
    prepared,
    active,
    disabled,
    cleanupPendingDelete,
    cleanupExpired
}
