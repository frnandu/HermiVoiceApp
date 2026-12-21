package de.hermi.voice.settings

import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.widget.SwitchCompat
import de.hermi.voice.R
import de.hermi.voice.config.AppConfig
import de.hermi.voice.wake.WakeModel
import de.hermi.voice.wake.WakePhrases
import kotlin.concurrent.thread

/** Freihändiger Modus: Aktivierungswörter festlegen. Ein/Aus schaltet das Ohr-Symbol im Chat. */
class HandsFreeActivity : SettingsSectionActivity() {

    override val layoutRes: Int = R.layout.activity_hands_free
    override val titleRes: Int = R.string.wake_section_title

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val input = findViewById<EditText>(R.id.wakePhrasesInput)
        input.setText(WakePhrases.parse(config.wakePhrases).joinToString("\n"))
        findViewById<EditText>(R.id.stopWordsInput).setText(config.stopWords)
        findViewById<EditText>(R.id.followUpInput).setText(config.followUpSeconds.toString())
        findViewById<SwitchCompat>(R.id.interruptSwitch).apply {
            isChecked = config.interruptReading
            setOnCheckedChangeListener { _, checked -> config.interruptReading = checked }
        }
        findViewById<SwitchCompat>(R.id.anySpeechSwitch).apply {
            isChecked = config.interruptByAnySpeech
            setOnCheckedChangeListener { _, checked -> config.interruptByAnySpeech = checked }
        }
        findViewById<SwitchCompat>(R.id.wakeScreenSwitch).apply {
            isChecked = config.wakeScreen
            setOnCheckedChangeListener { _, checked -> config.wakeScreen = checked }
        }
        findViewById<Button>(R.id.wakeSaveButton).setOnClickListener { save(input.text.toString()) }
    }

    /** Speichert nur Wörter, deren Aussprache bekannt ist; sonst bliebe der Modus taub. */
    private fun save(input: String) {
        val status = findViewById<TextView>(R.id.wakeStatusText)
        val phrases = WakePhrases.parse(input).ifEmpty { listOf(WakePhrases.DEFAULT) }
        thread {
            val words = phrases.flatMap(WakePhrases::words)
            val unknown = WakePhrases.unknownWords(phrases, WakeModel.lexicon(this, words))
            runOnUiThread {
                if (phrases.any { WakePhrases.words(it).isEmpty() } || unknown.isNotEmpty()) {
                    status.text = getString(R.string.wake_unknown_words, unknown.joinToString(", ") { it.lowercase() })
                } else {
                    config.wakePhrases = phrases.joinToString("\n")
                    config.stopWords = findViewById<EditText>(R.id.stopWordsInput).text.toString()
                    val seconds = findViewById<EditText>(R.id.followUpInput)
                    config.followUpSeconds =
                        seconds.text.toString().toIntOrNull() ?: AppConfig.DEFAULT_FOLLOW_UP_SECONDS
                    seconds.setText(config.followUpSeconds.toString())
                    status.text = getString(R.string.wake_saved, phrases.joinToString(", "))
                }
            }
        }
    }
}
