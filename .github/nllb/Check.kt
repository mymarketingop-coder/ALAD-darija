import com.alad.app.core.offline.Nllb
import com.alad.app.core.offline.NllbTokenizer
import java.io.File

fun main(args: Array<String>) {
    val dir = File(args[0])
    val tokenizer = NllbTokenizer(File(dir, Nllb.TOKENIZER))
    // Same numbers as the reference tokenizer, written by reference.py
    var wrong = 0
    File(dir, "reference.tsv").forEachLine { line ->
        val (text, ids) = line.split("\t")
        val got = tokenizer.encode(text).joinToString(" ")
        if (got != ids) {
            wrong++
            println("DIFFERENT for '$text'\n  reference $ids\n  app       $got")
        }
    }
    println("tokenizer differences: $wrong")
    Nllb(dir, 4).use { model ->
        for ((from, text) in listOf(
            "en" to "Hello my friends, how are you today?",
            "en" to "I don't know what you want from me. Let's go home now.",
            "fr" to "Aujourd'hui nous allons apprendre à préparer un bon café.",
            "es" to "No puedo venir mañana porque tengo mucho trabajo."
        )) {
            val start = System.currentTimeMillis()
            val out = model.translate(text, from, "arz")
            println("$text\n  -> $out  (${System.currentTimeMillis() - start} ms)")
            check(out.any { it.code in 0x0621..0x064A }) { "no Arabic in the translation" }
        }
    }
    check(wrong == 0) { "tokenizer differs" }
}
