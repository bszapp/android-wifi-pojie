package io.github.bszapp.wifitoolbox.service;

oneway interface IMainServiceCallback {
    void onServiceError(String source, String operation, String message, String details);
}
