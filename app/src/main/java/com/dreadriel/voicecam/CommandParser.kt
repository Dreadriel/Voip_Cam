package com.dreadriel.voicecam

import java.util.Locale

/**
 * Fast, offline handling of plain commands ("ISO 400", "zoom 2x", "take a picture").
 * Anything it can't cover confidently goes to Claude.
 */
object CommandParser {

    data class Result(
        val changes: Map<String, Any?>,
        val takePhoto: Boolean,
        val burst: Int,
        val say: String,
        /** True when (almost) every word of the request was understood. */
        val confident: Boolean,
        val openGallery: Boolean = false,
    )

    private val FILLER = setOf(
        "a", "an", "the", "and", "please", "set", "to", "it", "camera", "change", "make", "put", "turn",
        "switch", "use", "go", "can", "you", "now", "then", "my", "me", "on", "at", "of", "with", "mode",
        "i", "want", "would", "like", "could", "let's", "lets", "just", "okay", "ok", "hey", "also", "into",
        "for", "up", "down", "in", "out", "be", "is", "too", "bit", "little", "more", "some", "this", "that",
    )

    private val NUMBER_WORDS = mapOf(
        "zero" to "0", "one" to "1", "two" to "2", "three" to "3", "four" to "4", "five" to "5",
        "six" to "6", "seven" to "7", "eight" to "8", "nine" to "9", "ten" to "10", "fifteen" to "15",
        "twenty" to "20", "thirty" to "30", "half" to "0.5",
    )

    fun parse(raw: String): Result? {
        var t = " " + raw.lowercase(Locale.US)
            .replace(Regex("[,!?]"), " ")
            .replace(Regex("(\\d)\\.(?!\\d)"), "$1")
            .replace(Regex("\\.$"), "") + " "
        for ((w, d) in NUMBER_WORDS) t = t.replace(Regex("\\b$w\\b"), d)

        val ch = linkedMapOf<String, Any?>()
        val said = mutableListOf<String>()
        var take = false
        var burst = 1
        var gallery = false

        fun rule(re: String, f: (MatchResult) -> Unit) {
            val r = Regex(re)
            r.findAll(t).toList().forEach(f)
            t = r.replace(t, " ")
        }

        // Capture
        rule("\\b(take|shoot|snap|grab|capture)\\s+(\\d+)\\s+(photos|pictures|pics|shots|images)\\b") {
            take = true; burst = it.groupValues[2].toInt(); said += "Taking $burst photos"
        }
        rule("\\bburst( of)?\\s+(\\d+)\\b") { take = true; burst = it.groupValues[2].toInt(); said += "Taking $burst photos" }
        rule("\\b(take|snap|shoot|grab)\\s+(a|the|one)?\\s*(photo|picture|pic|shot|selfie|image)\\b|\\bcheese\\b|\\bshoot\\b|\\bcapture\\b|\\bsnap\\b") {
            if (!take) { take = true; said += "Taking the photo" }
        }

        rule("\\bclick\\b") { if (!take) { take = true; said += "Click" } }

        // Gallery
        rule("\\b(open|show|see|view|review)( me)?( the| my)? (gallery|photos|pictures|pics|last (photo|picture|shot))\\b|\\bgallery\\b") {
            gallery = true; said += "Opening the gallery"
        }

        // Reset
        rule("\\b(reset( everything| all| settings)?|full auto|everything auto(matic)?|auto everything|back to auto)\\b") {
            ch["reset"] = true; said += "Back to full auto"
        }

        // ISO
        rule("\\biso\\s+(auto|automatic)\\b|\\bauto(matic)? iso\\b") { ch["iso"] = "auto"; said += "ISO auto" }
        rule("\\biso(?: to| at| of)?\\s*(\\d{2,5})\\b") { ch["iso"] = it.groupValues[1].toInt(); said += "ISO ${it.groupValues[1]}" }

        // Shutter
        rule("\\bshutter( speed)?\\s+(auto|automatic)\\b|\\bauto(matic)? shutter\\b") { ch["shutter"] = "auto"; said += "Shutter auto" }
        rule("\\bshutter( speed)?(?: to| at| of)?\\s+(1\\s*/\\s*|1 over |one over )(\\d+)(th|ths|st|nd|rd)?\\b") {
            val d = it.groupValues[3].toDouble(); ch["shutter"] = 1.0 / d; said += "Shutter 1/${it.groupValues[3]}"
        }
        rule("\\bshutter( speed)?(?: to| at| of)?\\s+(\\d+(\\.\\d+)?)\\s*(s|sec|secs|second|seconds)\\b") {
            ch["shutter"] = it.groupValues[2].toDouble(); said += "Shutter ${it.groupValues[2]} seconds"
        }
        rule("\\bshutter( speed)?(?: to| at| of)?\\s+(\\d{2,5})(th|ths)?\\b") {
            val d = it.groupValues[2].toDouble(); ch["shutter"] = 1.0 / d; said += "Shutter 1/${it.groupValues[2]}"
        }

        // Exposure compensation
        rule("\\b(exposure|ev|brightness|exposure compensation)(?: to| at| of)?\\s+(plus|minus|\\+|-)?\\s*(\\d+(\\.\\d+)?)\\b") {
            val sign = if (it.groupValues[2] == "minus" || it.groupValues[2] == "-") -1 else 1
            ch["exposure_compensation"] = sign * it.groupValues[3].toDouble(); said += "Exposure ${if (sign < 0) "minus" else "plus"} ${it.groupValues[3]}"
        }
        rule("\\b(exposure|ev)\\s+(zero|0|normal|reset)\\b") { ch["exposure_compensation"] = 0.0; said += "Exposure reset" }
        rule("\\b(brighter|lighter)\\b") { ch["exposure_compensation_delta"] = 0.7; said += "Brighter" }
        rule("\\bdarker\\b") { ch["exposure_compensation_delta"] = -0.7; said += "Darker" }

        // Aspect ratio
        rule("\\b(16 ?(:|by|x|to) ?9|widescreen)\\b") { ch["aspect_ratio"] = "16:9"; said += "16 by 9" }
        rule("\\b4 ?(:|by|x|to) ?3\\b") { ch["aspect_ratio"] = "4:3"; said += "4 by 3" }

        // Zoom
        rule("\\bzoom( in)?( to)?\\s+(\\d+(\\.\\d+)?)\\s*(x|times)?\\b") { ch["zoom"] = it.groupValues[3].toDouble(); said += "Zoom ${it.groupValues[3]}x" }
        rule("\\b(\\d+(\\.\\d+)?)\\s*(x|times) zoom\\b|\\b(\\d+(\\.\\d+)?)x\\b") {
            val v = (it.groupValues[1].ifEmpty { it.groupValues[4] }).toDouble(); ch["zoom"] = v; said += "Zoom ${v}x"
        }
        rule("\\bzoom in\\b") { ch["zoom_delta"] = 1.0; said += "Zooming in" }
        rule("\\bzoom out\\b") { ch["zoom_delta"] = -1.0; said += "Zooming out" }
        rule("\\b(ultra ?wide|wide angle|zoom all the way out)\\b") { ch["zoom"] = 0.5; said += "Widest view" }
        rule("\\bno zoom|reset zoom\\b") { ch["zoom"] = 1.0; said += "Zoom 1x" }

        // Lens
        rule("\\b(front|selfie) camera\\b|\\bselfie mode\\b") { ch["camera"] = "front"; said += "Front camera" }
        rule("\\b(back|rear|main) camera\\b") { ch["camera"] = "back"; said += "Back camera" }
        rule("\\b(flip|switch|change) (the )?(camera|lens)\\b") { ch["camera"] = "toggle"; said += "Switching camera" }

        // Flash / torch
        rule("\\b(torch|flashlight|light)\\s+(on|off)\\b|\\bturn (on|off) the (torch|flashlight|light)\\b") {
            val on = it.value.contains(" on"); ch["torch"] = on; said += "Light ${if (on) "on" else "off"}"
        }
        rule("\\bflash\\s+(on|off|auto|automatic)\\b|\\b(no|auto) flash\\b") {
            val v = when {
                it.value.contains("auto") -> "auto"; it.value.contains("off") || it.value.contains("no ") -> "off"; else -> "on"
            }
            ch["flash"] = v; said += "Flash $v"
        }

        // White balance
        rule("\\b(white balance|wb)\\s+(auto|automatic|daylight|sunny|cloudy|overcast|shade|tungsten|incandescent|indoor|fluorescent|twilight)\\b") {
            val v = if (it.groupValues[2].startsWith("auto")) "auto" else CameraEngine.normalizeWb(it.groupValues[2])
            ch["white_balance"] = v; said += "White balance ${CameraEngine.pretty(v)}"
        }

        // Timer
        rule("\\b(timer|self timer|countdown)\\s+(off|none|0)\\b|\\bno timer\\b") { ch["timer_seconds"] = 0; said += "Timer off" }
        rule("\\b(timer|self timer|countdown)( of| for)?\\s+(\\d+)\\s*(s|sec|secs|second|seconds)?\\b|\\b(\\d+) second timer\\b") {
            val v = (it.groupValues[3].ifEmpty { it.groupValues[5] }).toInt(); ch["timer_seconds"] = v; said += "Timer $v seconds"
        }

        // Modes
        rule("\\bnight mode\\b") { ch["mode"] = "night"; said += "Night mode" }
        rule("\\bportrait mode\\b|\\bbokeh\\b") { ch["mode"] = "portrait"; said += "Portrait mode" }
        rule("\\bhdr( on| mode)?\\b") { ch["mode"] = "hdr"; said += "HDR" }
        rule("\\b(photo|normal|standard|regular) mode\\b") { ch["mode"] = "photo"; said += "Photo mode" }

        // Colour effects
        rule("\\b(black and white|black & white|monochrome|mono|grayscale|greyscale)\\b") { ch["color_effect"] = "mono"; said += "Black and white" }
        rule("\\bsepia\\b") { ch["color_effect"] = "sepia"; said += "Sepia" }
        rule("\\b(no effect|remove (the )?effect|normal colou?rs?|full colou?r|in colou?r)\\b") { ch["color_effect"] = "none"; said += "Normal colour" }

        // Focus
        rule("\\b(auto ?focus|af)( on)?\\b") { ch["focus"] = "auto"; said += "Autofocus" }
        rule("\\bmacro\\b|\\bclose ?up\\b") { ch["focus"] = "macro"; said += "Macro focus" }
        rule("\\bfocus (at |on |to )?infinity\\b") { ch["focus_distance_m"] = 1000.0; said += "Focus at infinity" }
        rule("\\bfocus (at |on |to )?(\\d+(\\.\\d+)?)\\s*(m|meter|meters|metre|metres|cm|centimeters|centimetres|feet|foot|ft)\\b") {
            var d = it.groupValues[2].toDouble()
            when (it.groupValues[4]) { "cm", "centimeters", "centimetres" -> d /= 100; "feet", "foot", "ft" -> d *= 0.3048 }
            ch["focus_distance_m"] = d; said += "Focus at ${it.groupValues[2]} ${it.groupValues[4]}"
        }

        // Locks
        rule("\\b(lock|hold) (the )?exposure\\b") { ch["exposure_lock"] = true; said += "Exposure locked" }
        rule("\\bunlock (the )?exposure\\b") { ch["exposure_lock"] = false; said += "Exposure unlocked" }
        rule("\\b(lock|hold) (the )?(white balance|colou?r)\\b") { ch["white_balance_lock"] = true; said += "White balance locked" }
        rule("\\bunlock (the )?(white balance|colou?r)\\b") { ch["white_balance_lock"] = false; said += "White balance unlocked" }

        if (ch.isEmpty() && !take && !gallery) return null
        val leftovers = t.split(Regex("\\s+")).filter { it.isNotBlank() && it !in FILLER }
        return Result(ch, take, burst, said.joinToString(", ") + ".", confident = leftovers.size <= 1, openGallery = gallery)
    }
}
