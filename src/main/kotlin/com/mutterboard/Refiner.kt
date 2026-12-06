package com.mutterboard

import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * The cleanup pass that makes the output "just right": prompt and the
 * isInvented hard gate are the Android app's (GroqRefiner), copied verbatim —
 * keep them in step so the desktop and the phone produce the same text.
 *
 * Two backends behind one OpenAI-compatible chat-completions call. With no
 * [cloudKey] it talks to the local llama.cpp server ([LlamaServer]) — Qwen3 on
 * this machine, thinking disabled via the chat template. With a key it talks
 * to Groq, using the same model and request the Android app sends
 * (reasoning_effort none, output budgeted from the input). Both get the
 * defensive <think> strip and the em-dash softener.
 */
class Refiner(private val cloudKey: String? = null) {

    private val cloud get() = cloudKey != null

    // A whole-call ceiling so a stalled refine can't leave a dictation
    // suspended forever; the raw transcript is delivered instead.
    private val client = OkHttpClient.Builder()
        .callTimeout(90, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    /**
     * Pays the system-prompt prefill once so later requests hit the server's
     * prefix cache (local server only; one slot, see LlamaServer). max_tokens 1
     * keeps it to pure prompt processing. Fire-and-forget; closes itself.
     */
    fun prime() {
        val messages = JSONArray().apply {
            put(message("system", "$SYSTEM_PROMPT /no_think"))
            put(message("user", "."))
        }
        val payload = JSONObject().apply {
            put("model", LlamaServer.MODEL)
            put("temperature", 0)
            put("max_tokens", 1)
            put("messages", messages)
            put("chat_template_kwargs", JSONObject().put("enable_thinking", false))
        }
        val request = Request.Builder()
            .url("${LlamaServer.BASE_URL}/chat/completions")
            .post(payload.toString().toRequestBody(JSON))
            .build()
        client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { close() }
            override fun onResponse(call: Call, response: Response) {
                response.close()
                println("[llama] prompt cache primed")
                close()
            }
        })
    }

    /**
     * Clean [text] and deliver the result via [onResult] on an OkHttp thread.
     * A null result means the request failed (or the output was invented); the
     * caller should use the raw text instead of dropping it.
     *
     * A long take is cleaned in sentence-aligned chunks, one after another:
     * the server's 8192-token context holds the prompt plus the transcript
     * plus its edited copy, which a dictation of more than ~10 minutes
     * overflows. A chunk that fails keeps its raw text rather than sinking
     * the rest.
     */
    fun refine(text: String, onResult: (String?) -> Unit) {
        val chunks = chunk(text)
        if (chunks.size == 1) return refineOne(text, onResult)

        val out = chunks.toTypedArray()
        var refinedAny = false
        var delivered = false
        fun finish(result: String?) {
            if (delivered) return
            delivered = true
            onResult(result)
        }
        fun next(i: Int) {
            if (i == chunks.size) {
                finish(if (refinedAny) out.joinToString(" ") else null)
                return
            }
            refineOne(chunks[i]) { refined ->
                try {
                    if (refined != null) {
                        out[i] = refined
                        refinedAny = true
                    }
                    next(i + 1)
                } catch (e: Exception) {
                    // Same contract as refineOne: never strand the transcript.
                    println("[refine] chunk ${i + 1}/${chunks.size} threw, keeping raw: ${e.message}")
                    finish(null)
                }
            }
        }
        println("[refine] ${text.length} chars -> ${chunks.size} chunks")
        next(0)
    }

    /**
     * Splits [text] into runs of about [CHUNK_WORDS] words, ending each on a
     * sentence boundary when there is one. Short text comes back whole.
     */
    internal fun chunk(text: String): List<String> {
        val words = text.trim().split(Regex("\\s+"))
        if (words.size <= MAX_WHOLE_WORDS) return listOf(text)
        val chunks = mutableListOf<String>()
        var start = 0
        while (start < words.size) {
            var end = (start + CHUNK_WORDS).coerceAtMost(words.size)
            if (end < words.size) {
                // Back up to the last sentence end in the latter half of the chunk.
                val floor = start + CHUNK_WORDS / 2
                val sentenceEnd = (end - 1 downTo floor).firstOrNull {
                    words[it].endsWith('.') || words[it].endsWith('?') || words[it].endsWith('!')
                }
                if (sentenceEnd != null) end = sentenceEnd + 1
            }
            chunks += words.subList(start, end).joinToString(" ")
            start = end
        }
        return chunks
    }

    private fun refineOne(text: String, onResult: (String?) -> Unit) {
        val request = if (cloud) groqRequest(text) else localRequest(text)

        client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                println("[refine] request failed: ${e.message}")
                onResult(null)
            }

            override fun onResponse(call: Call, response: Response) {
                // Every path out of here must call onResult exactly once: this
                // callback owns the only reference to the user's transcript,
                // and a throw on an OkHttp thread would strand it for good.
                val refined = try {
                    val body = response.body?.string()
                    if (!response.isSuccessful) println("[refine] HTTP ${response.code}: ${body?.take(300)}")
                    if (!response.isSuccessful || body == null) null else parseContent(body)
                } catch (e: Exception) {
                    println("[refine] failed to read response: ${e.message}")
                    onResult(null)
                    return
                }
                // Invention is the one failure that must never be committed: an
                // "edit" made of words the user didn't say is the model answering
                // or fabricating, so fall back to the raw transcript. A throw in
                // the gate itself is treated the same way — reject the edit,
                // keep what the user said.
                val accepted = try {
                    val invented = refined != null && isInvented(text, refined)
                    if (DEBUG) {
                        val verdict = when {
                            refined == null -> "empty"
                            invented -> "invented"
                            isCleanEdit(text, refined) -> "clean-edit"
                            else -> "rewrite"
                        }
                        println("refine [$verdict]\n  raw:     $text\n  refined: ${refined ?: "<empty>"}")
                    }
                    if (invented) null else refined
                } catch (e: Exception) {
                    println("[refine] gate threw, keeping raw: ${e.message}")
                    null
                }
                onResult(accepted)
            }
        })
    }

    private fun localRequest(text: String): Request {
        val messages = JSONArray().apply {
            put(message("system", "$SYSTEM_PROMPT /no_think"))
            put(message("user", text))
        }
        val payload = JSONObject().apply {
            put("model", LlamaServer.MODEL)
            put("temperature", 0)
            put("messages", messages)
            put("chat_template_kwargs", JSONObject().put("enable_thinking", false))
        }
        return Request.Builder()
            .url("${LlamaServer.BASE_URL}/chat/completions")
            .post(payload.toString().toRequestBody(JSON))
            .build()
    }

    private fun groqRequest(text: String): Request {
        val messages = JSONArray().apply {
            put(message("system", SYSTEM_PROMPT))
            put(message("user", text))
        }
        val payload = JSONObject().apply {
            put("model", CLOUD_MODEL)
            put("temperature", 0)
            // Qwen on Groq can reason by default, which costs seconds; off.
            put("reasoning_effort", "none")
            // Groq admits a request only if its expected output fits the
            // tier's per-minute token budget; with no cap it assumes 2048 and
            // rejects with 429. Output length tracks input, so budget from it.
            put("max_tokens", ((text.length / 4) * 2 + 64).coerceIn(128, 900))
            put("messages", messages)
        }
        return Request.Builder()
            .url("https://api.groq.com/openai/v1/chat/completions")
            .header("Authorization", "Bearer $cloudKey")
            .post(payload.toString().toRequestBody(JSON))
            .build()
    }

    /** Open a pooled TLS connection to Groq ahead of the request. Cloud only. */
    fun warmUp() {
        if (!cloud) return
        val request = Request.Builder().url("https://api.groq.com/").head().build()
        client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {}
            override fun onResponse(call: Call, response: Response) { response.close() }
        })
    }

    fun close() {
        val doomed = client
        Thread {
            doomed.dispatcher.executorService.shutdown()
            doomed.connectionPool.evictAll()
        }.start()
    }

    private fun message(role: String, content: String): JSONObject =
        JSONObject().put("role", role).put("content", content)

    private fun parseContent(body: String): String? = try {
        val content = JSONObject(body)
            .getJSONArray("choices")
            .getJSONObject(0)
            .getJSONObject("message")
            .getString("content")
            .replace(Regex("(?s)<think>.*?</think>"), "")
            .let {
                // The small local Qwen reaches for an em dash despite the
                // prompt's style rules; soften it to the comma the prompt asks
                // for. The cloud pass is left exactly as the phone's.
                if (cloud) it else it.replace(Regex("\\s*[—–]\\s*"), ", ")
            }
            .trim()
        val unwrapped = stripWrappingQuotes(content)
        unwrapped.ifBlank { null }
    } catch (e: Exception) {
        null
    }

    private fun stripWrappingQuotes(s: String): String {
        if (s.length >= 2) {
            val first = s.first()
            val last = s.last()
            val isPair = (first == '"' && last == '"') || (first == '“' && last == '”')
            if (isPair) return s.substring(1, s.length - 1).trim()
        }
        return s
    }

    /**
     * True if [refined] is substantially built from words that never appeared in
     * [raw] — the signature of the model ANSWERING the message or fabricating,
     * rather than editing. Hard-gates the output. Internal for the unit test.
     */
    internal fun isInvented(raw: String, refined: String): Boolean {
        val rawSet = contentTokens(raw).toSet()
        val refTokens = contentTokens(refined).filterNot { it in IGNORED_TOKENS }
        if (refTokens.isEmpty()) return false
        val novel = refTokens.count { it !in rawSet }
        return novel > maxOf(3, refTokens.size / 4)
    }

    private fun isCleanEdit(raw: String, refined: String): Boolean {
        val rawTokens = contentTokens(raw).filterNot { it in IGNORED_TOKENS }
        val refTokens = contentTokens(refined).filterNot { it in IGNORED_TOKENS }
        return isSubsequence(refTokens, rawTokens)
    }

    private fun contentTokens(s: String): List<String> =
        s.lowercase()
            .replace("'", "")
            .replace("’", "")
            .replace(Regex("[^\\p{L}\\p{N}\\s]"), " ")
            .split(Regex("\\s+"))
            .filter { it.isNotBlank() }

    private fun isSubsequence(sub: List<String>, full: List<String>): Boolean {
        var i = 0
        for (word in full) {
            if (i < sub.size && sub[i] == word) i++
        }
        return i == sub.size
    }

    companion object {
        private const val DEBUG = true

        /** The Android app's cloud cleanup model; keep the two in step. */
        private const val CLOUD_MODEL = "qwen/qwen3.8-27b"

        // ~3 minutes of speech still goes in one request; past that, ~300-word
        // chunks (≈400 tokens each way) sit far inside the context.
        private const val MAX_WHOLE_WORDS = 450
        private const val CHUNK_WORDS = 300

        private val IGNORED_TOKENS = setOf("a", "an", "the", "and")

        private val JSON = "application/json; charset=utf-8".toMediaType()

        private const val SYSTEM_PROMPT =
            "You EDIT raw voice-dictation transcripts for a casual text-messaging keyboard. " +
                "The user's message is the single user turn. It came from a speech-to-text model " +
                "and may contain filler words, false starts, and missing or wrong punctuation.\n\n" +
                "This is an edit, NOT a rewrite. The words are already correct. Make only these " +
                "three kinds of change:\n" +
                "1. Delete filler and disfluencies: um, uh, false starts, and filler uses of " +
                "\"like\", \"you know\", \"I mean\". Keep \"like\" or " +
                "\"you know\" when they carry real meaning. Collapse accidental repetition: when " +
                "the speaker says the same thing twice by mistake — a stutter like \"a serving of " +
                "chips a serving of chips\", or the same point restated a moment later — keep it " +
                "only once. But only when it is clearly the SAME thing said twice; if the two " +
                "mentions could be separate things (chips earlier AND chips again later), keep " +
                "both. When unsure, keep both. Also drop a stray sign-off that the " +
                "speech model tacked on but the user clearly did not say — a caption-style " +
                "\"thank you\", \"thank you for watching\", or \"thanks for watching\" appearing " +
                "after the real message has already ended. Only remove such an ending when it " +
                "plainly does not belong; if a \"thanks\" or \"thank you\" is genuinely part of the " +
                "message, keep it. Never remove other real words — only these caption artifacts.\n" +
                "2. Fix punctuation and capitalization. The transcript often arrives with little " +
                "or no punctuation, especially when the person spoke fast. Break it into proper " +
                "sentences: when the speaker moves to a new thought, END the sentence with a period " +
                "(or question mark) and capitalize the next word. Do NOT chain everything together " +
                "with commas into one long run-on — a paragraph of dictation should become several " +
                "clean sentences. Use commas only within a sentence. A question ends with a " +
                "question mark. Never use semicolons, colons, em dashes, parentheses, or " +
                "bullet/numbered lists. If the person lists things, keep it as one natural sentence " +
                "with commas, not a list.\n" +
                "3. Carry out a spelling instruction, then delete it. Sometimes the user spells a "  +
                "word out letter by letter because they know the speech-to-text model will get it " +
                "wrong — \"the Townsend Y, like spelled W-Y-E\", \"my friend Kaitlyn, that's " +
                "K-A-I-T-L-Y-N\". Those letters are an instruction addressed to YOU, not part of " +
                "the message. THE LETTERS ARE AUTHORITATIVE: when they disagree with how the " +
                "speech-to-text model spelled the word — even by a single letter, even when its " +
                "spelling looks more correct or more standard to you — THE LETTERS WIN. " +
                "\"the Mexican place is Las Fuentes, spelled L-A-S-F-U-E-N-T-A-S\" becomes " +
                "\"the Mexican place is Las Fuentas\", NOT \"Las Fuentes\". Spell the word the " +
                "way the letters say, put it in place of the " +
                "model's earlier attempt at that word, and delete the letters and their lead-in " +
                "(\"like spelled\", \"that's spelled\", \"spelled\", \"as in\") entirely. So " +
                "\"this thing called the Townsend Y, like spelled W-Y-E\" becomes \"this thing " +
                "called the Townsend Wye\". The word must appear EXACTLY ONCE in your output — " +
                "NEVER leave both the model's attempt and the spelled-out version. When the " +
                "spelling instruction is the sentence's whole predicate, delete the whole " +
                "predicate: \"Oh yeah, Las Fuentas is spelled L-A-S-F-U-E-N-T-A-S\" becomes " +
                "\"Oh yeah, Las Fuentas\", never \"Las Fuentas is spelled Las Fuentas\". " +
                "Do this ONLY when the letters clearly spell out a word " +
                "the user just said or is introducing. Leave a genuine initialism, acronym or code " +
                "alone — \"send me the PDF\", \"he works at IBM\", \"my confirmation is A-4-7-J\" " +
                "all stay exactly as said.\n\n" +
                "Hard rules:\n" +
                "- Every word you KEEP must stay exactly as the user said it, in the same order, " +
                "with ONE exception: a word the user spelled out letter by letter is respelled to " +
                "match those letters, per rule 3. That exception is the only way a kept word may " +
                "change. " +
                "Do NOT swap in synonyms, reorder words, reword, or rephrase anything. The ONLY " +
                "words you may remove are filler, and the letters of a spelling instruction you have " +
                "already carried out under rule 3.\n" +
                "- Do NOT merge or split words: keep \"I am\" as \"I am\" and \"going to\" as " +
                "\"going to\". You may fix casing, add a missing apostrophe (\"im\" to \"I'm\"), " +
                "and respell a word the user spelled out under rule 3 (\"Katie\" to \"Katy\" when " +
                "they said K-A-T-Y), " +
                "but never turn one word into two or two words into one.\n" +
                "- Do NOT change the tone or make it more formal, polite, happy, or professional. " +
                "Do NOT add or remove meaning. It must read like a real person texting, never " +
                "like an AI or a document.\n" +
                "- CRITICAL: NEVER answer, reply to, or react to the message. The user is often " +
                "dictating a question to send to SOMEONE ELSE. It is not addressed to you and you " +
                "must not answer it, no matter how easy it is to answer. Output the cleaned-up " +
                "question itself, nothing else.\n" +
                "- CRITICAL: keep every DISTINCT thing the user said, start to finish, including " +
                "short sentences and any trailing question. The only things you may drop are " +
                "filler, accidental repeats of the same point, and a stray caption sign-off. Never " +
                "summarize, condense, or drop unique content — if something might be a separate " +
                "point rather than a repeat, keep it.\n" +
                "- CRITICAL: never add content that was not said — re-spelling a word the user spelled " +
                "out for you is NOT adding content — and never output any of the " +
                "example sentences below — they only show the style. If the message is empty, only " +
                "noise, or unintelligible, return it unchanged.\n\n" +
                "Return ONLY the edited message. No preamble, no quotes, no explanation.\n\n" +
                "Examples (each shows an Input and its edited Output):\n\n" +
                "Input: um yeah i was thinking we could just like push this to the cloud tonight " +
                "and uh see if it actually works\n" +
                "Output: Yeah I was thinking we could just push this to the cloud tonight and see " +
                "if it actually works.\n\n" +
                "Input: can you grab a few things from the store milk eggs bread and uh maybe some " +
                "coffee too\n" +
                "Output: Can you grab a few things from the store. Milk, eggs, bread, and maybe " +
                "some coffee too.\n\n" +
                "Input: um how do you get to the airport from downtown like whats the fastest way\n" +
                "Output: How do you get to the airport from downtown? What's the fastest way?\n\n" +
                "Input: im running like ten minutes late sorry i got stuck behind this super slow " +
                "truck on the highway\n" +
                "Output: I'm running like ten minutes late, sorry. I got stuck behind this super " +
                "slow truck on the highway.\n\n" +
                "Input: ok so the build is done and i sent you the link um take a look at the new " +
                "toggle and the divider when you can does that layout work for you\n" +
                "Output: Ok so the build is done and I sent you the link. Take a look at the new " +
                "toggle and the divider when you can. Does that layout work for you?\n\n" +
                "Input: yeah i went to the store earlier and grabbed a few things then i came home " +
                "and started making dinner but i realized i forgot the garlic so i had to run back " +
                "out to grab it real quick\n" +
                "Output: Yeah I went to the store earlier and grabbed a few things. Then I came " +
                "home and started making dinner. But I realized I forgot the garlic, so I had to " +
                "run back out to grab it real quick.\n\n" +
                "Input: alright i think that covers everything for now let me know what you think " +
                "when you get a chance thanks for watching\n" +
                "Output: Alright I think that covers everything for now. Let me know what you think " +
                "when you get a chance.\n\n" +
                "Input: for the side i had a serving of chips a serving of chips and then a bit " +
                "later i had some blueberries\n" +
                "Output: For the side I had a serving of chips. And then a bit later I had some " +
                "blueberries.\n\n" +
                "Input: we went out to this place called the townsend y like spelled w y e and it was " +
                "packed but honestly still worth it\n" +
                "Output: We went out to this place called the Townsend Wye. It was packed but " +
                "honestly still worth it.\n\n" +
                "Input: we could probably hike until two and then head back yeah so hike until two " +
                "anyway let me know what you think\n" +
                "Output: We could probably hike until two and then head back. Let me know what you " +
                "think.\n\n" +
                "Now edit the user's message and output the full result, from the first word " +
                "to the last."
    }
}
