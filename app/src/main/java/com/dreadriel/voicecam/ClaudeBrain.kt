package com.dreadriel.voicecam

import com.anthropic.client.AnthropicClient
import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.anthropic.core.JsonValue
import com.anthropic.errors.AnthropicServiceException
import com.anthropic.models.messages.MessageCreateParams
import com.anthropic.models.messages.OutputConfig
import com.anthropic.models.messages.Tool
import java.time.Duration

/**
 * Turns a spoken request plus the camera's current state into setting changes,
 * using Claude with a single "set_camera" tool. Call [ask] off the main thread.
 */
class ClaudeBrain(apiKey: String, private val model: String) {

    data class Answer(
        val say: String,
        val changes: Map<String, Any?>,
        val takePhoto: Boolean,
        val burst: Int,
        val openGallery: Boolean = false,
    )

    private val client: AnthropicClient = AnthropicOkHttpClient.builder()
        .apiKey(apiKey)
        .timeout(Duration.ofSeconds(40))
        .maxRetries(1)
        .build()

    /** Recent turns as plain text, so "a bit more" or "undo that" make sense. */
    private val history = ArrayDeque<Pair<String, String>>()

    fun ask(request: String, cameraContext: String): Answer {
        val b = MessageCreateParams.builder()
            .model(model)
            .maxTokens(4000L)
            .system(SYSTEM)
            .outputConfig(OutputConfig.builder().effort(OutputConfig.Effort.LOW).build())
            .addTool(TOOL)
        for ((u, a) in history) { b.addUserMessage(u); b.addAssistantMessage(a) }
        val userTurn = "$cameraContext\n\nRequest: \"$request\""
        b.addUserMessage(userTurn)

        val msg = try {
            client.messages().create(b.build())
        } catch (e: AnthropicServiceException) {
            return Answer(
                when (e.statusCode()) {
                    401 -> "Claude rejected the API key. Check it in settings."
                    429 -> "Claude is rate limiting us. Try again in a moment."
                    529, 503 -> "Claude is overloaded right now. Try again shortly."
                    else -> "Claude returned an error (${e.statusCode()})."
                }, emptyMap(), false, 1
            )
        } catch (e: Exception) {
            return Answer("I couldn't reach Claude. Check your internet connection.", emptyMap(), false, 1)
        }

        if (msg.stopReason().map { it.toString() }.orElse("") == "refusal") {
            return Answer("Claude declined that one.", emptyMap(), false, 1)
        }

        val texts = mutableListOf<String>()
        var changes: Map<String, Any?> = emptyMap()
        var take = false
        var gallery = false
        var burst = 1
        var say: String? = null
        for (block in msg.content()) {
            block.text().ifPresent { texts += it.text() }
            block.toolUse().ifPresent { tu ->
                if (tu.name() == "set_camera") {
                    @Suppress("UNCHECKED_CAST")
                    val input = (tu._input().convert(Map::class.java) as? Map<String, Any?>) ?: emptyMap()
                    say = input["say"]?.toString()
                    take = input["take_photo"] == true
                    gallery = input["open_gallery"] == true
                    burst = (input["burst_count"] as? Number)?.toInt() ?: 1
                    changes = input.filterKeys { it in SETTING_KEYS && input[it] != null }
                }
            }
        }
        val spoken = (say ?: texts.joinToString(" ")).trim().ifEmpty { "Done." }

        history.addLast(request to (spoken + if (changes.isNotEmpty() || take) " [applied: $changes${if (take) ", took photo" else ""}]" else ""))
        while (history.size > 8) history.removeFirst()
        return Answer(spoken, changes, take, burst, gallery)
    }

    companion object {
        const val DEFAULT_MODEL = "claude-opus-5-5"
        val MODELS = linkedMapOf(
            "claude-opus-5-5" to "Claude Opus 5.5 (smartest)",
            "claude-sonnet-5-5" to "Claude Sonnet 5.5 (balanced)",
            "claude-haiku-5-5" to "Claude Haiku 5.5 (fastest, cheapest)",
        )

        private val SYSTEM = """
            You are Rhett, the voice of a camera app on a Samsung Galaxy S24 FE. The user talks to you
            while framing a shot. You are an expert photographer: turn what they say, whether a precise
            setting ("ISO 800, shutter 1/60") or a look or situation ("make it moody", "my kid is running
            around", "it's too yellow", "dreamy portrait at sunset"), into concrete camera settings.

            How to respond:
            - When any setting should change, or they want a photo, call set_camera exactly once.
              Include only the fields that should change. Put your spoken reply in its "say" field.
            - For questions or chat with nothing to change, just answer in plain text.
            - Spoken replies are read aloud: one or two short sentences, no markdown, no lists, and
              mention the key values you chose (for example "ISO 100 and 1/500 to freeze the motion").
            - Respect the camera's supported ranges and lists given with each request. If something
              can't be done on this phone, say so briefly and offer the closest alternative.

            Photography rules for this app:
            - Setting iso or shutter switches exposure to manual. If you set one, also choose a sensible
              value for the other based on the current auto values and the scene, unless the user fixed it.
              Use "auto" to hand exposure back to the camera.
            - Brighter or darker without a specific number: adjust exposure_compensation (about 0.7 EV
              per step) and leave ISO and shutter on auto, unless they are in manual already.
            - Motion: faster shutter (1/500 or quicker for sports and kids). Low light on a tripod: long
              shutter, low ISO. Handheld: keep the shutter at 1/30 or faster on the main lens.
            - Warmer means white_balance cloudy or shade; cooler means fluorescent or incandescent.
            - The modes night, portrait (background blur), hdr, auto_enhance and face_retouch are
              Samsung's processing. They take over exposure and colour, so manual iso, shutter, white
              balance, focus and colour effects are paused while one is on. Pick a mode only if it is
              listed as supported.
            - "Undo", "a bit more", "like before" refer to the earlier turns in this conversation.
            - reset returns everything to automatic; use it when they ask for auto or to start over.
        """.trimIndent()

        private fun p(type: String, desc: String, enum: List<Any>? = null, extra: Map<String, Any> = emptyMap()): JsonValue {
            val m = linkedMapOf<String, Any>("type" to type, "description" to desc)
            if (enum != null) m["enum"] = enum
            m.putAll(extra)
            return JsonValue.from(m)
        }

        private fun numOrAuto(desc: String): JsonValue = JsonValue.from(
            mapOf("description" to desc, "anyOf" to listOf(mapOf("type" to "number"), mapOf("type" to "string", "enum" to listOf("auto"))))
        )

        val SETTING_KEYS = setOf(
            "reset", "camera", "mode", "iso", "shutter", "exposure_compensation", "white_balance", "focus",
            "focus_distance_m", "zoom", "flash", "torch", "color_effect", "scene", "sharpness",
            "noise_reduction", "stabilization", "exposure_lock", "white_balance_lock", "aspect_ratio", "timer_seconds",
        )

        val TOOL: Tool = Tool.builder()
            .name("set_camera")
            .description("Change camera settings, take a photo, and/or open the Gallery. Include only fields that should change. Always include 'say'.")
            .inputSchema(
                Tool.InputSchema.builder()
                    .properties(
                        Tool.InputSchema.Properties.builder()
                            .putAdditionalProperty("say", p("string", "Short spoken reply (1-2 sentences, no markdown)."))
                            .putAdditionalProperty("reset", p("boolean", "Return every setting to automatic before applying the others."))
                            .putAdditionalProperty("camera", p("string", "Which camera to use.", listOf("back", "front")))
                            .putAdditionalProperty("mode", p("string", "Shooting mode. Non-photo modes are Samsung processing and pause manual settings.", listOf("photo", "night", "portrait", "hdr", "auto_enhance", "face_retouch")))
                            .putAdditionalProperty("iso", numOrAuto("Sensor ISO, or 'auto'."))
                            .putAdditionalProperty("shutter", numOrAuto("Shutter time in seconds (0.002 = 1/500), or 'auto'."))
                            .putAdditionalProperty("exposure_compensation", p("number", "Exposure compensation in EV, absolute (e.g. -1.0, 0, 0.7)."))
                            .putAdditionalProperty("white_balance", p("string", "White balance preset.", listOf("auto", "daylight", "cloudy", "shade", "twilight", "incandescent", "fluorescent", "warm_fluorescent")))
                            .putAdditionalProperty("focus", p("string", "Focus mode. Use focus_distance_m for manual.", listOf("auto", "macro", "manual")))
                            .putAdditionalProperty("focus_distance_m", p("number", "Manual focus distance in meters; 1000 means infinity. Implies manual focus."))
                            .putAdditionalProperty("zoom", p("number", "Zoom ratio, e.g. 0.6 for ultra wide, 1, 3 for telephoto."))
                            .putAdditionalProperty("flash", p("string", "Flash for photos.", listOf("off", "on", "auto")))
                            .putAdditionalProperty("torch", p("boolean", "Keep the flash light on continuously."))
                            .putAdditionalProperty("color_effect", p("string", "Colour effect.", listOf("none", "mono", "sepia", "negative", "solarize", "posterize", "aqua", "whiteboard", "blackboard")))
                            .putAdditionalProperty("scene", p("string", "Camera scene preset (only if listed as supported).", listOf("none", "action", "portrait_scene", "landscape", "night_scene", "sunset", "sports", "party", "candlelight", "snow", "beach", "fireworks", "backlight_hdr")))
                            .putAdditionalProperty("sharpness", p("string", "Edge sharpening.", listOf("off", "normal", "high")))
                            .putAdditionalProperty("noise_reduction", p("string", "Noise reduction strength.", listOf("off", "normal", "high")))
                            .putAdditionalProperty("stabilization", p("boolean", "Optical image stabilization."))
                            .putAdditionalProperty("exposure_lock", p("boolean", "Lock auto exposure."))
                            .putAdditionalProperty("white_balance_lock", p("boolean", "Lock auto white balance."))
                            .putAdditionalProperty("aspect_ratio", p("string", "Photo shape.", listOf("4:3", "16:9")))
                            .putAdditionalProperty("timer_seconds", p("integer", "Self-timer before a photo, 0 to 30 seconds."))
                            .putAdditionalProperty("take_photo", p("boolean", "Take a photo after applying the settings."))
                            .putAdditionalProperty("open_gallery", p("boolean", "Open the phone's Gallery to review photos."))
                            .putAdditionalProperty("burst_count", p("integer", "How many photos to take in a row (1-20).", extra = mapOf("minimum" to 1, "maximum" to 20)))
                            .build()
                    )
                    .required(listOf("say"))
                    .build()
            )
            .build()
    }
}
