package dev.flow.dictation

/** Cuts text into pieces the gateway can read in one request, at sentence ends where it can. */
object SpeechChunks {
    /** The gateway reads at most this many characters per request. */
    const val MAX_CHARS = 1200

    private val SENTENCE = Regex("[^.!?\\n]+[.!?]*\\s*|\\n+")

    fun split(text: String, max: Int = MAX_CHARS): List<String> {
        val chunks = ArrayList<String>()
        val chunk = StringBuilder()
        fun push() {
            if (chunk.isNotBlank()) chunks.add(chunk.toString().trim())
            chunk.setLength(0)
        }
        for (match in SENTENCE.findAll(text)) {
            var rest = match.value
            while (rest.length > max) {
                val cut = rest.lastIndexOf(' ', max)
                val at = if (cut > max / 2) cut else max
                if (chunk.length + at > max) push()
                chunk.append(rest, 0, at)
                push()
                rest = rest.substring(at)
            }
            if (chunk.length + rest.length > max) push()
            chunk.append(rest)
        }
        push()
        return chunks
    }
}
