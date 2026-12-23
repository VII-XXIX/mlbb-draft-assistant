package com.mlbb.draftassistant

import com.mlbb.draftassistant.core.ManifestVerifier
import com.mlbb.draftassistant.vision.ROILayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64

class ManifestVerifierTest {

    private fun generateP256KeyPair() = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()

    private fun sign(payload: ByteArray, privateKey: java.security.PrivateKey): String {
        val s = Signature.getInstance("SHA256withECDSA")
        s.initSign(privateKey)
        s.update(payload)
        return Base64.getEncoder().encodeToString(s.sign())
    }

    @Test
    fun verifiesValidSignatureAndRejectsTamperingOrWrongKey() {
        val goodKp = generateP256KeyPair()
        val badKp = generateP256KeyPair()
        val pubB64 = Base64.getEncoder().encodeToString(goodKp.public.encoded)
        val payload = """{"patch_version":"2.2.38","sha256":"abc123"}""".toByteArray(Charsets.UTF_8)
        val sig = sign(payload, goodKp.private)

        assertTrue(ManifestVerifier.verifyEcdsaSignature(payload, sig, pubB64))

        // Tampered byte must fail
        val tampered = """{"patch_version":"2.2.39","sha256":"abc123"}""".toByteArray(Charsets.UTF_8)
        assertFalse(ManifestVerifier.verifyEcdsaSignature(tampered, sig, pubB64))

        // Wrong signing key must fail
        val badSig = sign(payload, badKp.private)
        assertFalse(ManifestVerifier.verifyEcdsaSignature(payload, badSig, pubB64))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsInsecureHttpUrl() {
        ManifestVerifier.requireHttpsUrl("http://example.com/manifest.json")
    }

    @Test
    fun acceptsHttpsUrl() {
        val url = ManifestVerifier.requireHttpsUrl("https://github.com/VII-XXIX/mlbb-draft-assistant/releases/download/latest-data/manifest.json")
        assertEquals("https", url.protocol)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsOversizedResponseStream() {
        val tooBig = ByteArray(1024)
        ManifestVerifier.readBoundedBytes(ByteArrayInputStream(tooBig), maxBytes = 512)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsOutOfBoundsRoiJson() {
        val badRoi = """
            {"name":"bad","draft_format":"ban_10","banner_rect":[0.3,0.0,0.4,0.1],
             "ally_ban_slots":[[1.5,0.0,0.1,0.1]],"enemy_ban_slots":[[0.7,0.0,0.1,0.1]],
             "ally_pick_slots":[[0.0,0.1,0.1,0.1],[0.0,0.2,0.1,0.1],[0.0,0.3,0.1,0.1],[0.0,0.4,0.1,0.1],[0.0,0.5,0.1,0.1]],
             "enemy_pick_slots":[[0.9,0.1,0.1,0.1],[0.9,0.2,0.1,0.1],[0.9,0.3,0.1,0.1],[0.9,0.4,0.1,0.1],[0.9,0.5,0.1,0.1]]}
        """.trimIndent()
        ROILayout.fromJson(badRoi)
    }
}
