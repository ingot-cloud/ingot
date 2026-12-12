package com.ingot.framework.security.crypto.h2;

import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

class H2NegativeVectorTest {

    @Test
    void changingAnyBoundFieldFailsAuthentication() {
        byte[] cek = new byte[16];
        cek[0] = 5;
        byte[] wrapped = new byte[113];
        wrapped[0] = 0x04;
        byte[] nonce = new byte[16];
        nonce[0] = 1;
        byte[] plain = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
        byte[] context = context(wrapped, nonce, "1700000000000", "POST", "/iam/v1/me/password", "a=1&b=2", "k-vector");
        byte[] request = ContentCrypto.sealRequest(SuiteId.SM2_SM4GCM, cek, "k-vector", nonce, context, new byte[12], plain);
        assertThrows(H2Exception.class, () -> ContentCrypto.openRequest(SuiteId.SM2_SM4GCM, cek, "k-vector", nonce,
                context(wrapped, nonce, "1700000000000", "POST", "/iam/v1/me/password", "a=1&b=3", "k-vector"), request));
        assertThrows(H2Exception.class, () -> ContentCrypto.openRequest(SuiteId.SM2_SM4GCM, cek, "k-vector", nonce,
                context(wrapped, nonce, "1700000000000", "PUT", "/iam/v1/me/password", "a=1&b=2", "k-vector"), request));
        assertThrows(H2Exception.class, () -> ContentCrypto.openRequest(SuiteId.SM2_SM4GCM, cek, "k-vector", nonce,
                context(wrapped, nonce, "1700000000001", "POST", "/iam/v1/me/password", "a=1&b=2", "k-vector"), request));
        byte[] otherNonce = nonce.clone();
        otherNonce[15] = 9;
        assertThrows(H2Exception.class, () -> ContentCrypto.openRequest(SuiteId.SM2_SM4GCM, cek, "k-vector", nonce,
                context(wrapped, otherNonce, "1700000000000", "POST", "/iam/v1/me/password", "a=1&b=2", "k-vector"), request));
        byte[] otherWrapped = wrapped.clone();
        otherWrapped[10] ^= 0x01;
        assertThrows(H2Exception.class, () -> ContentCrypto.openRequest(SuiteId.SM2_SM4GCM, cek, "k-vector", nonce,
                context(otherWrapped, nonce, "1700000000000", "POST", "/iam/v1/me/password", "a=1&b=2", "k-vector"), request));

        byte[] responseAad = RequestContext.responseAad(SuiteId.SM2_SM4GCM, context, 200, "k-vector", "");
        byte[] response = ContentCrypto.sealResponse(SuiteId.SM2_SM4GCM, cek, "k-vector", nonce, responseAad, new byte[12], plain);
        assertThrows(H2Exception.class, () -> ContentCrypto.openResponse(SuiteId.SM2_SM4GCM, cek, "k-vector", nonce,
                RequestContext.responseAad(SuiteId.SM2_SM4GCM, context, 201, "k-vector", ""), response));
        assertThrows(H2Exception.class, () -> ContentCrypto.openResponse(SuiteId.SM2_SM4GCM, cek, "k-vector", nonce,
                RequestContext.responseAad(SuiteId.SM2_SM4GCM, context, 200, "k-other", ""), response));
        assertThrows(H2Exception.class, () -> ContentCrypto.openResponse(SuiteId.SM2_SM4GCM, cek, "k-vector", nonce,
                RequestContext.responseAad(SuiteId.SM2_SM4GCM, context, 200, "k-vector", "k-next"), response));
    }

    private static byte[] context(byte[] wrapped, byte[] nonce, String timestamp, String method, String path,
                                   String query, String kid) {
        return RequestContext.build(SuiteId.SM2_SM4GCM, kid, wrapped, nonce, timestamp, method, path, query, "1");
    }
}
