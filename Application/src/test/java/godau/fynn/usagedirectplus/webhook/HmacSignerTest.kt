package godau.fynn.usagedirectplus.webhook

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class HmacSignerTest {

    @Test
    fun signMatchesKnownRfcVector() {
        val secret = "test-secret"
        val timestampSeconds = 1_700_000_000L
        val body = """{"schemaVersion":1,"hello":"world"}""".toByteArray(Charsets.UTF_8)

        val signature = HmacSigner.sign(secret, timestampSeconds, body)

        assertThat(signature).isEqualTo(
            "sha256=d0778fab85790a0613e4d92873b302b939952123a3b217dab2c46e34383707b4"
        )
    }

    @Test
    fun signDependsOnSecretTimestampAndRawUtf8Body() {
        val baseBody = """{"app":"Café 🚀"}""".toByteArray(Charsets.UTF_8)
        val base = HmacSigner.sign("secret-a", 1_700_000_000L, baseBody)

        assertThat(base).matches("^sha256=[0-9a-f]{64}$")
        assertThat(HmacSigner.sign("secret-b", 1_700_000_000L, baseBody)).isNotEqualTo(base)
        assertThat(HmacSigner.sign("secret-a", 1_700_000_001L, baseBody)).isNotEqualTo(base)
        assertThat(
            HmacSigner.sign("secret-a", 1_700_000_000L, """{"app":"Cafe 🚀"}""".toByteArray(Charsets.UTF_8))
        ).isNotEqualTo(base)
    }
}
