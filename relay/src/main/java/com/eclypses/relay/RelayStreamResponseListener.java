package com.eclypses.relay;

import java.util.List;
import java.util.Map;

public interface RelayStreamResponseListener {
    void relayStreamResponse(
            int statusCode,
            boolean success,
            String responseStr,
            String errorMessage,
            Map<String, List<String>> responseHeaders);

    /**
     * The upload or download failed with no HTTP reply and a typed cause:
     * {@link RelayClientCertificateException} ({@code handshake_refused}),
     * {@link RelayClientIdentityUnavailableException} or {@link RelayServerCertificateUntrustedException}.
     * Without an override this calls {@link #relayStreamResponse} with status -1 and the cause's message.
     */
    default void onFailure(Throwable cause) {
        relayStreamResponse(-1, false, null, cause.getMessage(), null);
    }
}
