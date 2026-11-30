package com.eclypses.relay;

import java.util.List;
import java.util.Map;

public interface RelaySseListener {
    void onOpened(String streamId, int statusCode, Map<String, List<String>> responseHeaders);

    void onData(String streamId, byte[] data);

    void onCompleted(String streamId);

    void onCancelled(String streamId);

    void onError(String streamId, int statusCode, String errorMessage, Map<String, List<String>> responseHeaders);

    /**
     * The stream failed with no HTTP reply and a typed cause: {@link RelayClientCertificateException}
     * ({@code handshake_refused}), {@link RelayClientIdentityUnavailableException} or
     * {@link RelayServerCertificateUntrustedException}. Without an override this calls
     * {@link #onError} with status -1 and the cause's message.
     */
    default void onFailure(String streamId, Throwable cause) {
        onError(streamId, -1, cause.getMessage(), null);
    }
}
