package org.futo.inputmethod.latin.uix.actions

import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.traversalIndex
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.futo.inputmethod.latin.ATLCompat
import org.futo.inputmethod.latin.R
import org.futo.inputmethod.latin.Subtypes
import org.futo.inputmethod.latin.SubtypesSetting
import org.futo.inputmethod.latin.uix.getSettingBlocking
import org.futo.inputmethod.latin.uix.ANIMATE_BUBBLE
import org.futo.inputmethod.latin.uix.AUDIO_FOCUS
import org.futo.inputmethod.latin.uix.Action
import org.futo.inputmethod.latin.uix.ActionWindow
import org.futo.inputmethod.latin.uix.CAN_EXPAND_SPACE
import org.futo.inputmethod.latin.uix.CloseResult
import org.futo.inputmethod.latin.uix.DISALLOW_SYMBOLS
import org.futo.inputmethod.latin.uix.ENABLE_SOUND
import org.futo.inputmethod.latin.uix.GEMINI_CLEAN_FILLERS
import org.futo.inputmethod.latin.uix.GEMINI_SILENCE_STOP_SECONDS
import org.futo.inputmethod.latin.uix.GEMINI_TERMS
import org.futo.inputmethod.latin.uix.GEMINI_TRANSLATE_TARGET
import org.futo.inputmethod.latin.uix.parseGeminiTerms
import org.futo.inputmethod.latin.uix.GEMINI_VOICE_ENABLED
import org.futo.inputmethod.latin.uix.KeyboardManagerForAction
import org.futo.inputmethod.latin.uix.PREFER_BLUETOOTH
import org.futo.inputmethod.latin.uix.PersistentActionState
import org.futo.inputmethod.latin.uix.ResourceHelper
import org.futo.inputmethod.latin.uix.USE_PERSONAL_DICT
import org.futo.inputmethod.latin.uix.USE_VAD_AUTOSTOP
import org.futo.inputmethod.latin.uix.VERBOSE_PROGRESS
import org.futo.inputmethod.latin.uix.getSetting
import org.futo.inputmethod.latin.uix.setSetting
import org.futo.inputmethod.latin.uix.settings.SettingsActivity
import org.futo.inputmethod.latin.uix.utils.ModelOutputSanitizer
import org.futo.inputmethod.latin.xlm.UserDictionaryObserver
import org.futo.inputmethod.updates.openURI
import org.futo.voiceinput.shared.ModelDoesNotExistException
import org.futo.voiceinput.shared.RecognizerView
import org.futo.voiceinput.shared.RecognizerViewListener
import org.futo.voiceinput.shared.RecognizerViewSettings
import org.futo.voiceinput.shared.RecordingSettings
import org.futo.voiceinput.shared.SoundPlayer
import org.futo.voiceinput.shared.types.Language
import org.futo.voiceinput.shared.types.ModelLoader
import org.futo.voiceinput.shared.types.getLanguageFromWhisperString
import org.futo.voiceinput.shared.ui.MicrophoneDeviceState
import org.futo.voiceinput.shared.BUILTIN_ENGLISH_MODEL
import org.futo.voiceinput.shared.gemini.GeminiConfig
import org.futo.voiceinput.shared.gemini.GeminiLiveException
import org.futo.voiceinput.shared.gemini.GeminiTranslate
import org.futo.voiceinput.shared.gemini.messageRes
import org.futo.voiceinput.shared.whisper.DecodingConfiguration
import org.futo.voiceinput.shared.whisper.ModelManager
import org.futo.voiceinput.shared.whisper.MultiModelRunConfiguration
import java.util.Locale

val SystemVoiceInputAction = Action(
    icon = R.drawable.mic_fill,
    name = R.string.action_system_voice_input_title,
    simplePressImpl = { it, _ ->
        it.triggerSystemVoiceInput()
    },
    persistentState = null,
    windowImpl = null,
    shownInEditor = false
)


@Composable
fun NoModelInstalled(locale: Locale) {
    val context = LocalContext.current
    Box(modifier = Modifier
        .fillMaxSize()
        .clickable(
            enabled = true,
            onClickLabel = null,
            onClick = {
                context.openURI("https://keyboard.futo.tech/voice-input-models", true)
            },
            role = null,
            indication = null,
            interactionSource = remember { MutableInteractionSource() })) {
        Text(
            stringResource(
                R.string.action_voice_input_no_model_for_language_x_installed,
                locale.getDisplayName(locale)
            ), modifier = Modifier
                .align(Alignment.Center)
                .padding(8.dp), textAlign = TextAlign.Center)
    }
}

class VoiceInputPersistentState(val manager: KeyboardManagerForAction) : PersistentActionState {
    val modelManager = ModelManager(manager.getContext())
    val soundPlayer: SoundPlayer? = if(ATLCompat.IsATL) null else SoundPlayer(manager.getContext())
    val userDictionaryObserver = UserDictionaryObserver(manager.getContext())

    override suspend fun cleanUp() {
        modelManager.cleanUp()
    }

    override fun close() {
        runBlocking { modelManager.cleanUp() }
        userDictionaryObserver.unregister()
    }
}

private class VoiceInputActionWindow(
    val manager: KeyboardManagerForAction, val state: VoiceInputPersistentState,
    // OmniVerte: null when no Whisper model fits the language — allowed only with
    // a Gemini key, Whisper is then just an unavailable fallback.
    val model: ModelLoader?, val locales: List<Locale>,
    val geminiApiKey: String? = null,
    // OmniVerte: voice translate — the take is rendered in this language
    // (needs geminiApiKey). Null: plain dictation.
    val translateTo: String? = null
) : ActionWindow(), RecognizerViewListener {
    val context = manager.getContext()

    private var shouldPlaySounds: Boolean = false

    // OmniVerte: all languages added in "Languages & Models".
    private fun enabledLocales(): List<Locale> = try {
        context.getSettingBlocking(SubtypesSetting).map { Subtypes.getLocale(it.split(":")[0]) }
    } catch (_: Exception) {
        emptyList()
    }
    private fun loadSettings(): RecognizerViewSettings {
        val enableSound = context.getSetting(ENABLE_SOUND)
        val verboseFeedback = false//context.getSetting(VERBOSE_PROGRESS)
        val disallowSymbols = context.getSetting(DISALLOW_SYMBOLS)
        val useBluetoothAudio = context.getSetting(PREFER_BLUETOOTH)
        val requestAudioFocus = context.getSetting(AUDIO_FOCUS)
        val canExpandSpace = context.getSetting(CAN_EXPAND_SPACE)
        val useVAD = context.getSetting(USE_VAD_AUTOSTOP)
        val usePersonalDict = context.getSetting(USE_PERSONAL_DICT)
        val animateBubble = context.getSetting(ANIMATE_BUBBLE)
        val cleanFillers = context.getSetting(GEMINI_CLEAN_FILLERS)
        val silenceStopSeconds = context.getSetting(GEMINI_SILENCE_STOP_SECONDS)
        val geminiTerms = parseGeminiTerms(context.getSetting(GEMINI_TERMS))
        translateGlossary = geminiTerms

        // OmniVerte: without a model the run configuration needs a placeholder;
        // GeminiConfig.whisperFallback = false keeps AudioRecognizer off it.
        val primaryModel = model ?: BUILTIN_ENGLISH_MODEL
        val languageSpecificModels = mutableMapOf<Language, ModelLoader>()
        val allowedLanguages = locales.mapNotNull { getLanguageFromWhisperString(it.language) }.toSet()
        val glossary = if(usePersonalDict) {
            state.userDictionaryObserver.getWords(locales).filter { it.shortcut.isNullOrEmpty() }.map { it.word }
        } else {
            emptyList()
        }

        shouldPlaySounds = enableSound

        return RecognizerViewSettings(
            shouldShowInlinePartialResult = false,
            shouldShowVerboseFeedback = verboseFeedback,
            shouldAnimateBubble = animateBubble,
            modelRunConfiguration = MultiModelRunConfiguration(
                primaryModel = primaryModel,
                languageSpecificModels = languageSpecificModels
            ),
            decodingConfiguration = DecodingConfiguration(
                glossary = glossary,
                languages = allowedLanguages,
                suppressSymbols = disallowSymbols
            ),
            recordingConfiguration = RecordingSettings(
                preferBluetoothMic = useBluetoothAudio,
                requestAudioFocus = requestAudioFocus,
                canExpandSpace = canExpandSpace,
                useVADAutoStop = useVAD
            ),
            gemini = geminiApiKey?.let { key ->
                GeminiConfig(
                    apiKey = key,
                    // Current layout first, then every other enabled keyboard language,
                    // so mixed speech works without switching layouts.
                    languages = (locales + enabledLocales()).map { it.language }.distinct(),
                    // The user's own terms first: buildSetup keeps the first 100.
                    vocabulary = (geminiTerms + glossary).distinct(),
                    cleanFillers = cleanFillers,
                    silenceStopMs = silenceStopSeconds * 1000L,
                    whisperFallback = model != null
                )
            }
        )
    }

    private var translateGlossary: List<String> = emptyList()
    private var translating: MutableState<Boolean> = mutableStateOf(false)
    private var translateJob: Job? = null

    private var recognizerView: MutableState<RecognizerView?> = mutableStateOf(null)
    private var modelException: MutableState<ModelDoesNotExistException?> = mutableStateOf(null)

    private val initJob = manager.getLifecycleScope().launch(Dispatchers.Default) {
        yield()
        val settings = loadSettings()

        yield()
        val recognizerView = try {
            RecognizerView(
                context = manager.getContext(),
                listener = this@VoiceInputActionWindow,
                settings = settings,
                lifecycleScope = manager.getLifecycleScope(),
                modelManager = state.modelManager
            )
        } catch(e: ModelDoesNotExistException) {
            modelException.value = e
            return@launch
        }

        this@VoiceInputActionWindow.recognizerView.value = recognizerView

        //yield()
        recognizerView.reset()

        //yield()
        recognizerView.start()
    }

    private var inputTransaction = manager.createInputTransaction()

    @Composable
    private fun ModelDownloader(modelException: ModelDoesNotExistException) {
        NoModelInstalled(locales.firstOrNull() ?: Locale.ROOT)
    }

    @Composable
    override fun windowName(): String {
        return stringResource(
            if (translateTo != null) R.string.omniverte_voice_translate_title else R.string.action_voice_input_title
        )
    }

    @Composable
    override fun WindowContents(keyboardShown: Boolean) {
        if (translating.value) {
            Column(
                modifier = Modifier.fillMaxSize().padding(8.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                CircularProgressIndicator(modifier = Modifier.size(32.dp))
                Text(
                    stringResource(R.string.omniverte_voice_translate_working, translateTo ?: ""),
                    modifier = Modifier.padding(top = 12.dp),
                    textAlign = TextAlign.Center
                )
            }
            return
        }
        Box(modifier = Modifier
            .fillMaxSize()
            .clickable(
                enabled = true,
                onClickLabel = null,
                onClick = { recognizerView.value?.finish() },
                role = null,
                indication = null,
                interactionSource = remember { MutableInteractionSource() })
            .semantics(mergeDescendants = true) {
                traversalIndex = -1.0f
            }) {
            Box(modifier = Modifier.align(Alignment.Center)) {
                when {
                    modelException.value != null -> ModelDownloader(modelException.value!!)
                    recognizerView.value != null -> recognizerView.value!!.Content()
                }
            }
        }
    }

    override fun close(): CloseResult {
        translateJob?.cancel()
        inputTransaction.cancel()
        runBlocking { initJob.cancelAndJoin() }
        recognizerView.value?.cancel()
        state.modelManager.cancelAll()
        return CloseResult.Default
    }

    private var wasFinished = false
    private var cancelPlayed = false
    override fun cancelled() {
        if (!wasFinished) {
            if (shouldPlaySounds && !cancelPlayed) {
                state.soundPlayer?.playCancelSound()
                cancelPlayed = true
            }
            inputTransaction.cancel()
        }
    }

    override fun recordingStarted(device: MicrophoneDeviceState) {
        if (shouldPlaySounds) {
            state.soundPlayer?.playStartSound()
        }

        // Only set the setting if bluetooth is available, else it would reset the setting
        // every time it's used without a bluetooth device connected.
        if(device.bluetoothAvailable) {
            manager.getLifecycleScope().launch {
                context.setSetting(PREFER_BLUETOOTH, device.bluetoothActive)
            }
        }
    }

    override fun finished(result: String) {
        wasFinished = true

        if (translateTo != null && geminiApiKey != null && result.isNotBlank()) {
            translateAndCommit(result, geminiApiKey, translateTo)
            return
        }

        manager.getLifecycleScope().launch(Dispatchers.Main) {
            val sanitized = ModelOutputSanitizer.sanitize(result, inputTransaction.textContext)
            inputTransaction.commit(sanitized)
            manager.announce(result)
            manager.closeActionWindow()
        }
    }

    /**
     * OmniVerte: like the desktop translate hotkey — on any failure the raw
     * transcript is inserted anyway, with a note saying why it is untranslated.
     */
    private fun translateAndCommit(raw: String, apiKey: String, target: String) {
        translating.value = true
        translateJob = manager.getLifecycleScope().launch(Dispatchers.Main) {
            val text = try {
                GeminiTranslate.translate(apiKey, raw, target, translateGlossary)
            } catch (e: GeminiLiveException) {
                val reason = context.getString(e.userKind.messageRes())
                Toast.makeText(
                    context,
                    context.getString(R.string.omniverte_voice_translate_failed, reason),
                    Toast.LENGTH_LONG
                ).show()
                raw
            }
            val sanitized = ModelOutputSanitizer.sanitize(text, inputTransaction.textContext)
            inputTransaction.commit(sanitized)
            manager.announce(text)
            manager.closeActionWindow()
        }
    }

    override fun partialResult(result: String) {
        // Translate mode: the source-language preview would only flash and be replaced.
        if (translateTo != null) return
        manager.getLifecycleScope().launch(Dispatchers.Main) {
            val sanitized = ModelOutputSanitizer.sanitize(result, inputTransaction.textContext)
            inputTransaction.updatePartial(sanitized)
        }
    }

    override fun requestPermission(onGranted: () -> Unit, onRejected: () -> Unit): Boolean {
        return false
    }

    override fun openSettings() {
        SettingsActivity.openToNavDest(context, "languages")
    }
}

private class VoiceTranslateNoKeyWindow : ActionWindow() {
    @Composable
    override fun windowName(): String {
        return stringResource(R.string.omniverte_voice_translate_title)
    }

    @Composable
    override fun WindowContents(keyboardShown: Boolean) {
        val context = LocalContext.current
        Box(modifier = Modifier
            .fillMaxSize()
            .clickable(
                enabled = true,
                onClickLabel = null,
                onClick = { SettingsActivity.openToNavDest(context, "voiceInput") },
                role = null,
                indication = null,
                interactionSource = remember { MutableInteractionSource() })) {
            Text(
                stringResource(R.string.omniverte_voice_translate_needs_key),
                modifier = Modifier.align(Alignment.Center).padding(8.dp),
                textAlign = TextAlign.Center
            )
        }
    }
}

private class VoiceInputNoModelWindow(val locale: Locale) : ActionWindow() {
    @Composable
    override fun windowName(): String {
        return stringResource(R.string.action_voice_input_title)
    }

    @Composable
    override fun WindowContents(keyboardShown: Boolean) {
        NoModelInstalled(locale)
    }
}

val VoiceInputAction = Action(icon = R.drawable.mic_fill,
    name = R.string.action_voice_input_title,
    simplePressImpl = null,
    keepScreenAwake = true,
    persistentState = { VoiceInputPersistentState(it) },
    windowImpl = { manager, persistentState ->
        val locales = manager.getActiveLocales()

        val model = ResourceHelper.tryFindingVoiceInputModelForLocale(manager.getContext(), locales.firstOrNull() ?: Locale.ROOT)
        val geminiApiKey = if (manager.getContext().getSettingBlocking(GEMINI_VOICE_ENABLED)) {
            GeminiVoiceKey.read(manager.getContext())
        } else null

        if(model == null && geminiApiKey == null) {
            VoiceInputNoModelWindow(locales.firstOrNull() ?: Locale.ROOT)
        } else {
            VoiceInputActionWindow(
                manager = manager, state = persistentState as VoiceInputPersistentState,
                locales = locales, model = model, geminiApiKey = geminiApiKey
            )
        }
    }
)

/**
 * OmniVerte: dictate in any language, get the text in the target language
 * (settings, English by default). Gemini Live transcribes, a Gemini text model
 * translates with the desktop OmniVerte translate prompt. Whisper still covers
 * a failed take when a model is installed; the translation itself needs the network.
 */
val VoiceTranslateAction = Action(icon = R.drawable.omniverte_translate,
    name = R.string.omniverte_voice_translate_title,
    simplePressImpl = null,
    keepScreenAwake = true,
    persistentState = { VoiceInputPersistentState(it) },
    windowImpl = { manager, persistentState ->
        val context = manager.getContext()
        val locales = manager.getActiveLocales()
        val geminiApiKey = if (context.getSettingBlocking(GEMINI_VOICE_ENABLED)) {
            GeminiVoiceKey.read(context)
        } else null

        if (geminiApiKey == null) {
            VoiceTranslateNoKeyWindow()
        } else {
            val target = context.getSettingBlocking(GEMINI_TRANSLATE_TARGET)
                .ifBlank { GeminiTranslate.DEFAULT_TARGET }
            VoiceInputActionWindow(
                manager = manager, state = persistentState as VoiceInputPersistentState,
                locales = locales,
                model = ResourceHelper.tryFindingVoiceInputModelForLocale(context, locales.firstOrNull() ?: Locale.ROOT),
                geminiApiKey = geminiApiKey,
                translateTo = target
            )
        }
    }
)
