// The MIT License (MIT)
//
// Copyright (c) Eclypses, Inc.
//
// All rights reserved.
//
// Permission is hereby granted, free of charge, to any person obtaining a copy
// of this software and associated documentation files (the "Software"), to deal
// in the Software without restriction, including without limitation the rights
// to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
// copies of the Software, and to permit persons to whom the Software is
// furnished to do so, subject to the following conditions:
//
// The above copyright notice and this permission notice shall be included in
// all copies or substantial portions of the Software.
//
// THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
// IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
// FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
// AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
// LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
// OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
// SOFTWARE.

package com.eclypses.relay;

/**
 * The server refused this client's certificate, or required one that was not presented.
 *
 * <p>{@link #getReason()} is one of {@code client_cert_required}, {@code client_cert_forbidden} and
 * {@code authz_revoked}, which the relay answered with HTTP 484, or {@code handshake_refused}, which
 * the client concluded from a TLS handshake the server ended after asking for a certificate. After
 * this the relay stops background traffic to that server until a call gets an answer or
 * {@link Relay#setClientIdentity} runs. Retrying with the same identity fails the same way.
 */
public class RelayClientCertificateException extends RelayException {

    public static final String CLIENT_CERT_REQUIRED = "client_cert_required";
    public static final String CLIENT_CERT_FORBIDDEN = "client_cert_forbidden";
    public static final String AUTHZ_REVOKED = "authz_revoked";
    public static final String HANDSHAKE_REFUSED = "handshake_refused";

    private final String reason;
    private final int statusCode;
    private final String serverMessage;

    public RelayClientCertificateException(String reason, int statusCode, String serverMessage,
                                           String message, Throwable cause) {
        super(message, cause);
        this.reason = reason;
        this.statusCode = statusCode;
        this.serverMessage = serverMessage == null ? "" : serverMessage;
    }

    /** {@code client_cert_required}, {@code client_cert_forbidden}, {@code authz_revoked} or {@code handshake_refused}. */
    public String getReason() {
        return reason;
    }

    /** 484, or -1 when no HTTP reply arrived ({@code handshake_refused}). */
    public int getStatusCode() {
        return statusCode;
    }

    /** The relay's own message, or "" when none arrived. */
    public String getServerMessage() {
        return serverMessage;
    }
}
