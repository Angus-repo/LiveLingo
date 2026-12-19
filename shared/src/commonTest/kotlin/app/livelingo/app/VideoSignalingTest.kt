package app.livelingo.app

import app.livelingo.core.*
import kotlinx.serialization.json.*
import kotlin.test.*

internal val testVideoOffer = listOf(
    "v=0", "o=- 123 1 IN IP4 127.0.0.1", "s=-", "t=0 0", "a=group:BUNDLE 0 1 2",
    "m=audio 9 UDP/TLS/RTP/SAVPF 111", "a=mid:0", "a=sendrecv", "a=rtpmap:111 opus/48000/2",
    "m=video 9 UDP/TLS/RTP/SAVPF 96 97", "a=mid:1", "a=sendonly", "a=rtpmap:96 VP8/90000", "a=rtpmap:97 H264/90000",
    "m=application 9 UDP/DTLS/SCTP webrtc-datachannel", "a=mid:2", "a=sctp-port:5000",
).joinToString("\r\n", postfix = "\r\n")

class VideoSignalingTest {
    private val openAi = FoundryConnection("https://api.openai.com", "gpt-live-1.2", ModelProvider.OPENAI)
    private val foundry = FoundryConnection("https://sample.openai.azure.com/openai/v1/", "office-live")

    @Test fun webrtcOfferUsesModelOrDeploymentWithNegotiatedAudioAndNoSocketCommands() {
        for (connection in listOf(openAi, foundry)) {
            val prompt = "Translate \"live\" speech.\nUse video as context."
            val body = WireJson.parseToJsonElement(videoOfferPayload(connection, prompt, testVideoOffer)).jsonObject
            assertEquals(setOf("session", "transport"), body.keys)
            val session = body.getValue("session").jsonObject
            assertEquals(connection.deployment, session.eventString("model"))
            assertEquals(prompt, session.eventString("instructions"))
            assertEquals("client", session.getValue("delegation").jsonObject.eventString("type"))
            assertEquals(setOf("output"), session.getValue("audio").jsonObject.keys)
            val transport = body.getValue("transport").jsonObject
            assertEquals("webrtc", transport.eventString("type"))
            assertEquals(testVideoOffer, transport.eventString("sdp"))
        }
    }

    @Test fun permitsBundledVideoButRejectsDisabledTracksAndMissingCodec() {
        val bundled = testVideoOffer.replace("video 9", "video 0").replace("a=mid:1", "a=mid:1\r\na=bundle-only")
        videoOfferPayload(openAi, "test", bundled)
        for (sdp in listOf(
            bundled.replace("a=mid:1", "a=mid:8"),
            testVideoOffer.replace("audio 9", "audio 0"),
            testVideoOffer.replace("video 9", "video 0"),
            testVideoOffer.replace("a=sendonly", "a=recvonly"),
            testVideoOffer.replace("H264", "VP9"),
            testVideoOffer.replace("97 H264", "98 H264"),
            testVideoOffer.substringBefore("m=application"),
        )) {
            val failure = assertFailsWith<TranslationFailure> { videoOfferPayload(openAi, "test", sdp) }
            assertEquals("INVALID_OFFER", failure.diagnostic?.code)
        }
    }

    @Test fun rejectsUnexpectedDestinationsAndNonLiveProtocols() {
        for (connection in listOf(
            openAi.copy(endpoint = "https://api.openai.com.example.com"),
            foundry.copy(endpoint = "https://sample.openai.azure.com/other"),
            foundry.copy(endpoint = "https://sample.openai.azure.com/?other"),
            foundry.copy(speechModel = SpeechModel.REALTIME_TRANSLATE),
        )) assertFailsWith<TranslationFailure> { videoOfferPayload(connection, "", testVideoOffer) }
    }
}
