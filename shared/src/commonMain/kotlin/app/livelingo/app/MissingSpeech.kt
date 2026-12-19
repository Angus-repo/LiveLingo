package app.livelingo.app

import app.livelingo.core.*

/** Recovery never guesses a Foundry deployment, changes providers, or runs for a different model. */
internal fun FoundryConnection.canRecoverSpeech(): Boolean =
    provider == ModelProvider.OPENAI && speechModel == SpeechModel.GPT_LIVE && deployment == GPT_LIVE_12_ID &&
        textDeployment.isNotBlank() && validationError() == null

internal fun FoundryConnection.asTranscriber(): FoundryConnection {
    check(canRecoverSpeech())
    return copy(deployment = SpeechModel.LIVE_TRANSCRIBE.modelId, speechModel = SpeechModel.LIVE_TRANSCRIBE,
        sourceTranscriptionModel = "")
}

/**
 * Count energetic 20 ms intervals in outgoing 24 kHz mono PCM16, not UI volume ticks.
 * This detects sustained signal, not speech. Silence, DC bias and isolated taps are insufficient.
 */
internal class MissingSpeechDetector {
    private var samples = 0L
    private var firstSignal = -1L
    private var energetic = 0L
    private var sum = 0L
    private var squares = 0L
    val substantial: Boolean get() = energetic >= 30 // at least 600 ms, even in a short call

    fun feed(pcm: ByteArray): Boolean {
        require(pcm.size % 2 == 0)
        for (i in 1 until pcm.size step 2) {
            val sample = (pcm[i].toInt() shl 8) or (pcm[i - 1].toInt() and 255)
            sum += sample
            squares += sample.toLong() * sample
            if (++samples % 480L == 0L) {
                // AC RMS above roughly -50 dBFS. Subtract the interval's DC component.
                if (squares * 480 - sum * sum >= 480L * 480 * 104 * 104) {
                    energetic++
                    if (firstSignal < 0) firstSignal = samples - 480
                }
                squares = 0
                sum = 0
            }
        }
        return substantial && samples - firstSignal >= 6L * 24_000
    }
}
