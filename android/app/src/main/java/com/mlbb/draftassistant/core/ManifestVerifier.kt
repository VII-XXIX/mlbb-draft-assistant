package com.mlbb.draftassistant.core

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URL
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/**
 * Cryptographic & transport guardrails for remote bundle/vision updates.
 * Uses SHA256withECDSA (P-256), supported natively on Android API 26–36 with zero extra libs.
 */
object ManifestVerifier {

    const val MAX_MANIFEST_BYTES = 256 * 1024       // 256 KB
    const val MAX_SIG_BYTES = 16 * 1024             // 16 KB
    const val MAX_BUNDLE_BYTES = 16 * 1024 * 1024   // 16 MB
    const val MAX_VISION_BYTES = 16 * 1024 * 1024   // 16 MB

    fun requireHttpsUrl(rawUrl: String): URL {
        val url = URL(rawUrl.trim())
        require(url.protocol.equals("https", ignoreCase = true)) {
            "Refusing insecure URL (HTTPS required): ${url.protocol}"
        }
        require(!url.host.isNullOrBlank()) { "URL host must not be empty" }
        return url
    }

    fun readBoundedBytes(stream: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = stream.read(buf)
            if (n < 0) break
            total += n
            require(total <= maxBytes) { "Remote response exceeded size limit ($maxBytes bytes)" }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    /**
     * Verify raw manifest bytes against a Base64-encoded DER ECDSA signature
     * using a Base64-encoded X.509 SPKI public key (PEM headers optional).
     */
    fun verifyEcdsaSignature(
        payload: ByteArray,
        signatureBase64: String,
        publicKeyBase64OrPem: String,
    ): Boolean = runCatching {
        val cleanKey = publicKeyBase64OrPem
            .replace("-----BEGIN PUBLIC KEY-----", "")
            .replace("-----END PUBLIC KEY-----", "")
            .replace(Regex("\\s+"), "")
        val cleanSig = signatureBase64.replace(Regex("\\s+"), "")
        if (cleanKey.isBlank() || cleanSig.isBlank()) return false

        val keyBytes = Base64.getDecoder().decode(cleanKey)
        val sigBytes = Base64.getDecoder().decode(cleanSig)
        val pubKey = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(keyBytes))
        val verifier = Signature.getInstance("SHA256withECDSA")
        verifier.initVerify(pubKey)
        verifier.update(payload)
        verifier.verify(sigBytes)
    }.getOrDefault(false)
}
