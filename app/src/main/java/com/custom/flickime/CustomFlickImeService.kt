package com.custom.flickime

import android.content.ClipboardManager
import android.content.Context
import android.inputmethodservice.InputMethodService
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo

class CustomFlickImeService : InputMethodService() {

    private lateinit var keyboardView: FlickKeyboardView

    private sealed class UndoAction {
        data class Insert(val length: Int) : UndoAction()
        data class Replace(val oldChar: String, val newChar: String) : UndoAction()
        data class Delete(val deletedText: String) : UndoAction()
    }

    private val undoStack = ArrayDeque<UndoAction>()
    private val composingBuffer = StringBuilder()
    private var conversionTriggered: Boolean = false
    private var clauseLength: Int = 0
    private var currentCandidates: List<String> = emptyList()
    private var selectedCandidateIndex: Int = -1

    private val clipboardHistory = mutableListOf<String>()
    private var clipboardManager: ClipboardManager? = null
    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener {
        captureCurrentClipboard()
    }

    override fun onCreate() {
        super.onCreate()
        clipboardManager = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        clipboardManager?.addPrimaryClipChangedListener(clipListener)
        captureCurrentClipboard()
    }

    override fun onDestroy() {
        clipboardManager?.removePrimaryClipChangedListener(clipListener)
        super.onDestroy()
    }

    private fun captureCurrentClipboard() {
        val cm = clipboardManager ?: return
        val clip = cm.primaryClip ?: return
        if (clip.itemCount > 0) {
            val text = clip.getItemAt(0).coerceToText(this)?.toString()?.trim()
            if (!text.isNullOrEmpty()) {
                addClipboardEntry(text)
            }
        }
    }

    private fun addClipboardEntry(text: String) {
        clipboardHistory.remove(text)
        clipboardHistory.add(0, text)
        if (clipboardHistory.size > 15) {
            clipboardHistory.removeAt(clipboardHistory.lastIndex)
        }
        if (::keyboardView.isInitialized) {
            keyboardView.updateClipboardHistory(clipboardHistory.toList())
        }
    }

    override fun onCreateInputView(): View {
        keyboardView = FlickKeyboardView(this).apply {
            updateClipboardHistory(clipboardHistory.toList())

            onJapaneseCharInput = { ch ->
                appendComposingHiragana(ch)
            }
            onDirectCommitText = { text ->
                commitComposingIfNeeded()
                commitWithHistory(text)
            }
            onConvertTap = {
                cycleConversionCandidate()
            }
            onCandidateSelected = { idx ->
                commitCandidateAt(idx)
            }
            onAdjustClause = { delta ->
                adjustClauseBoundary(delta)
            }
            onBackspace = {
                performBackspace()
            }
            onBulkDeleteStep = {
                deleteOneForBulk()
            }
            onBulkDeleteFinished = { deletedAll ->
                if (deletedAll.isNotEmpty()) {
                    pushUndo(UndoAction.Delete(deletedAll))
                }
            }
            onUndo = {
                performUndo()
            }
            onMoveCursor = { delta ->
                if (composingBuffer.isNotEmpty()) {
                    commitComposingIfNeeded()
                }
                moveCursor(delta)
            }
            onEnterKey = {
                if (composingBuffer.isNotEmpty()) {
                    if (conversionTriggered && selectedCandidateIndex in currentCandidates.indices) {
                        commitCandidateAt(selectedCandidateIndex)
                    } else {
                        commitRawHiragana()
                    }
                } else {
                    performEnter()
                }
            }
            onModifierAction = { modAction ->
                performModifierAction(modAction)
            }
            onCaseToggleTap = {
                performCaseToggle()
            }
            onClearClipboardHistory = {
                clipboardHistory.clear()
                updateClipboardHistory(emptyList())
            }
            onHeightChanged = {
                updateInputViewShown()
            }
        }
        return keyboardView
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        captureCurrentClipboard()
        clearComposingState()
        if (::keyboardView.isInitialized) {
            keyboardView.reloadSettings()
            keyboardView.resetTransientState()
        }
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        clearComposingState()
        super.onFinishInputView(finishingInput)
    }

    private fun appendComposingHiragana(ch: String) {
        val ic = currentInputConnection ?: return
        conversionTriggered = false
        clauseLength = 0
        composingBuffer.append(ch)
        refreshCandidatesAndComposing(ic, showConvertedPreview = false)
    }

    private fun activeTargetReading(): String {
        val raw = composingBuffer.toString()
        if (clauseLength in 1 until raw.length) {
            return raw.substring(0, clauseLength)
        }
        return raw
    }

    private fun activeRemainingTail(): String {
        val raw = composingBuffer.toString()
        if (clauseLength in 1 until raw.length) {
            return raw.substring(clauseLength)
        }
        return ""
    }

    private fun adjustClauseBoundary(delta: Int) {
        val ic = currentInputConnection ?: return
        val raw = composingBuffer.toString()
        if (raw.length < 2) return
        conversionTriggered = true
        val baseLen = if (clauseLength in 1 until raw.length) {
            clauseLength
        } else {
            KanaKanjiConverter.getFirstClauseLength(this, raw)
        }
        val nextLen = (baseLen + delta).coerceIn(1, raw.length)
        clauseLength = if (nextLen >= raw.length) 0 else nextLen
        refreshCandidatesAndComposing(ic, showConvertedPreview = true)
    }

    private fun refreshCandidatesAndComposing(
        ic: android.view.inputmethod.InputConnection,
        showConvertedPreview: Boolean = false
    ) {
        val raw = composingBuffer.toString()
        if (raw.isEmpty()) {
            clearComposingState()
            ic.setComposingText("", 1)
            return
        }
        if (clauseLength >= raw.length) {
            clauseLength = 0
        }
        val target = activeTargetReading()
        val tail = activeRemainingTail()
        currentCandidates = KanaKanjiConverter.getCandidates(this, target)

        if (!conversionTriggered) {
            selectedCandidateIndex = -1
            ic.setComposingText(raw, 1)
        } else {
            selectedCandidateIndex = if (currentCandidates.isNotEmpty()) 0 else -1
            val headPreview = if (showConvertedPreview && selectedCandidateIndex >= 0) {
                currentCandidates[selectedCandidateIndex]
            } else {
                target
            }
            ic.setComposingText(headPreview + tail, 1)
        }

        if (::keyboardView.isInitialized) {
            keyboardView.setComposingCandidates(
                currentCandidates,
                selectedCandidateIndex,
                canAdjustClause = raw.length >= 2,
                hasComposingText = true
            )
        }
    }

    private fun cycleConversionCandidate() {
        val ic = currentInputConnection ?: return
        if (composingBuffer.isEmpty()) return
        if (!conversionTriggered) {
            conversionTriggered = true
            refreshCandidatesAndComposing(ic, showConvertedPreview = true)
            return
        }
        if (currentCandidates.isEmpty()) return
        val baseIdx = if (selectedCandidateIndex < 0) 0 else selectedCandidateIndex
        selectedCandidateIndex = (baseIdx + 1) % currentCandidates.size
        val preview = currentCandidates[selectedCandidateIndex]
        val tail = activeRemainingTail()
        ic.setComposingText(preview + tail, 1)
        if (::keyboardView.isInitialized) {
            keyboardView.setComposingCandidates(
                currentCandidates,
                selectedCandidateIndex,
                canAdjustClause = composingBuffer.length >= 2,
                hasComposingText = true
            )
        }
    }

    private fun commitRawHiragana() {
        val ic = currentInputConnection ?: return
        if (composingBuffer.isEmpty()) return
        val raw = composingBuffer.toString()
        ic.commitText(raw, 1)
        pushUndo(UndoAction.Insert(raw.length))
        clearComposingState()
    }

    private fun commitCandidateAt(index: Int) {
        val ic = currentInputConnection ?: return
        if (composingBuffer.isEmpty()) return
        val raw = composingBuffer.toString()
        if (clauseLength in 1 until raw.length) {
            val head = raw.substring(0, clauseLength)
            val chosen = currentCandidates.getOrElse(index) { head }
            ic.commitText(chosen, 1)
            KanaKanjiConverter.recordSelection(this, head, chosen)
            pushUndo(UndoAction.Insert(chosen.length))
            composingBuffer.delete(0, clauseLength)
            clauseLength = 0
            conversionTriggered = false
            refreshCandidatesAndComposing(ic, showConvertedPreview = false)
            return
        }
        val chosen = currentCandidates.getOrElse(index) { raw }
        ic.commitText(chosen, 1)
        KanaKanjiConverter.recordSelection(this, raw, chosen)
        pushUndo(UndoAction.Insert(chosen.length))
        clearComposingState()
    }

    private fun commitComposingIfNeeded() {
        if (composingBuffer.isEmpty()) return
        if (!conversionTriggered || selectedCandidateIndex !in currentCandidates.indices) {
            commitRawHiragana()
            return
        }
        while (composingBuffer.isNotEmpty()) {
            val idx = if (selectedCandidateIndex in currentCandidates.indices) selectedCandidateIndex else 0
            commitCandidateAt(idx)
        }
    }

    private fun clearComposingState() {
        composingBuffer.clear()
        conversionTriggered = false
        clauseLength = 0
        currentCandidates = emptyList()
        selectedCandidateIndex = -1
        if (::keyboardView.isInitialized) {
            keyboardView.setComposingCandidates(emptyList(), -1, canAdjustClause = false, hasComposingText = false)
        }
    }

    private fun commitWithHistory(text: String) {
        val ic = currentInputConnection ?: return
        if (text.isEmpty()) return
        ic.commitText(text, 1)
        pushUndo(UndoAction.Insert(text.length))
    }

    private fun performBackspace() {
        val ic = currentInputConnection ?: return
        if (composingBuffer.isNotEmpty()) {
            if (conversionTriggered) {
                conversionTriggered = false
                clauseLength = 0
                refreshCandidatesAndComposing(ic, showConvertedPreview = false)
                return
            }
            clauseLength = 0
            composingBuffer.deleteCharAt(composingBuffer.length - 1)
            refreshCandidatesAndComposing(ic, showConvertedPreview = false)
            return
        }
        val selected = ic.getSelectedText(0)
        if (!selected.isNullOrEmpty()) {
            ic.commitText("", 1)
            pushUndo(UndoAction.Delete(selected.toString()))
            return
        }
        val before = ic.getTextBeforeCursor(1, 0)?.toString()
        if (!before.isNullOrEmpty()) {
            ic.deleteSurroundingText(1, 0)
            pushUndo(UndoAction.Delete(before))
        } else {
            sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
        }
    }

    private fun deleteOneForBulk(): String? {
        val ic = currentInputConnection ?: return null
        if (composingBuffer.isNotEmpty()) {
            conversionTriggered = false
            clauseLength = 0
            val removed = composingBuffer[composingBuffer.length - 1].toString()
            composingBuffer.deleteCharAt(composingBuffer.length - 1)
            refreshCandidatesAndComposing(ic, showConvertedPreview = false)
            return removed
        }
        val before = ic.getTextBeforeCursor(1, 0)?.toString()
        if (!before.isNullOrEmpty()) {
            ic.deleteSurroundingText(1, 0)
            return before
        }
        return null
    }

    private fun performUndo() {
        val ic = currentInputConnection ?: return
        if (composingBuffer.isNotEmpty()) {
            if (conversionTriggered) {
                conversionTriggered = false
                clauseLength = 0
                refreshCandidatesAndComposing(ic, showConvertedPreview = false)
                return
            }
            clearComposingState()
            ic.setComposingText("", 1)
            return
        }
        val action = undoStack.removeLastOrNull() ?: return
        when (action) {
            is UndoAction.Insert -> {
                ic.deleteSurroundingText(action.length, 0)
            }
            is UndoAction.Replace -> {
                ic.deleteSurroundingText(action.newChar.length, 0)
                ic.commitText(action.oldChar, 1)
            }
            is UndoAction.Delete -> {
                ic.commitText(action.deletedText, 1)
            }
        }
    }

    private fun moveCursor(delta: Int) {
        val keyCode = if (delta < 0) KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_RIGHT
        sendDownUpKeyEvents(keyCode)
    }

    private fun performEnter() {
        val ic = currentInputConnection ?: return
        val editorInfo = currentInputEditorInfo
        val imeOptions = editorInfo?.imeOptions ?: 0
        val inputType = editorInfo?.inputType ?: 0
        val actionId = imeOptions and EditorInfo.IME_MASK_ACTION
        val noEnterAction = (imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0
        val isMultiLine = (inputType and InputType.TYPE_TEXT_FLAG_MULTI_LINE) != 0 ||
            (inputType and InputType.TYPE_TEXT_FLAG_IME_MULTI_LINE) != 0

        val shouldPerformEditorAction = !noEnterAction &&
            actionId != EditorInfo.IME_ACTION_NONE &&
            actionId != EditorInfo.IME_ACTION_UNSPECIFIED &&
            (!isMultiLine || actionId == EditorInfo.IME_ACTION_SEND)

        if (shouldPerformEditorAction) {
            if (!ic.performEditorAction(actionId)) {
                sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER)
                pushUndo(UndoAction.Insert(1))
            }
        } else {
            sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER)
            pushUndo(UndoAction.Insert(1))
        }
    }

    private fun performModifierAction(action: FlickKeyboardView.ModifierAction) {
        val ic = currentInputConnection ?: return
        val targetMap = when (action) {
            FlickKeyboardView.ModifierAction.DAKUTEN -> MODIFIER_DAKUTEN_MAP
            FlickKeyboardView.ModifierAction.HANDAKUTEN -> MODIFIER_HANDAKUTEN_MAP
            FlickKeyboardView.ModifierAction.CYCLE -> MODIFIER_CYCLE_MAP
        }
        if (composingBuffer.isNotEmpty()) {
            val last = composingBuffer[composingBuffer.length - 1].toString()
            val next = targetMap[last] ?: return
            if (next == last) return
            conversionTriggered = false
            clauseLength = 0
            composingBuffer.setCharAt(composingBuffer.length - 1, next[0])
            refreshCandidatesAndComposing(ic, showConvertedPreview = false)
            return
        }
        val prev = ic.getTextBeforeCursor(1, 0)?.toString() ?: return
        val next = targetMap[prev] ?: return
        if (next == prev) return
        ic.deleteSurroundingText(1, 0)
        ic.commitText(next, 1)
        pushUndo(UndoAction.Replace(prev, next))
    }

    private fun performCaseToggle(): Boolean {
        val ic = currentInputConnection ?: return false
        val prev = ic.getTextBeforeCursor(1, 0)?.toString()
        if (prev != null && prev.length == 1 && (prev[0] in 'A'..'Z' || prev[0] in 'a'..'z')) {
            val ch = prev[0]
            val toggled = if (ch.isLowerCase()) ch.uppercaseChar().toString() else ch.lowercaseChar().toString()
            ic.deleteSurroundingText(1, 0)
            ic.commitText(toggled, 1)
            pushUndo(UndoAction.Replace(prev, toggled))
            return true
        }
        return false
    }

    private fun pushUndo(action: UndoAction) {
        if (undoStack.size >= 40) {
            undoStack.removeFirst()
        }
        undoStack.addLast(action)
    }

    companion object {
        private val MODIFIER_CYCLE_MAP: Map<String, String> = buildMap {
            fun cycle(vararg chars: String) {
                for (i in chars.indices) {
                    put(chars[i], chars[(i + 1) % chars.size])
                }
            }
            cycle("あ", "ぁ")
            cycle("い", "ぃ")
            cycle("う", "ぅ", "ゔ")
            cycle("え", "ぇ")
            cycle("お", "ぉ")
            cycle("か", "が")
            cycle("き", "ぎ")
            cycle("く", "ぐ")
            cycle("け", "げ")
            cycle("こ", "ご")
            cycle("さ", "ざ")
            cycle("し", "じ")
            cycle("す", "ず")
            cycle("せ", "ぜ")
            cycle("そ", "ぞ")
            cycle("た", "だ")
            cycle("ち", "ぢ")
            cycle("つ", "っ", "づ")
            cycle("て", "で")
            cycle("と", "ど")
            cycle("は", "ば", "ぱ")
            cycle("ひ", "び", "ぴ")
            cycle("ふ", "ぶ", "ぷ")
            cycle("へ", "べ", "ぺ")
            cycle("ほ", "ぼ", "ぽ")
            cycle("や", "ゃ")
            cycle("ゆ", "ゅ")
            cycle("よ", "ょ")
            cycle("わ", "ゎ")
            cycle("カ", "ガ")
            cycle("キ", "ギ")
            cycle("ク", "グ")
            cycle("ケ", "ゲ")
            cycle("コ", "ゴ")
            cycle("サ", "ザ")
            cycle("シ", "ジ")
            cycle("ス", "ズ")
            cycle("セ", "ゼ")
            cycle("ソ", "ゾ")
            cycle("タ", "ダ")
            cycle("チ", "ヂ")
            cycle("ツ", "ッ", "ヅ")
            cycle("テ", "デ")
            cycle("ト", "ド")
            cycle("ハ", "バ", "パ")
            cycle("ヒ", "ビ", "ピ")
            cycle("フ", "ブ", "プ")
            cycle("ヘ", "ベ", "ペ")
            cycle("ホ", "ボ", "ポ")
            cycle("ア", "ァ")
            cycle("イ", "ィ")
            cycle("ウ", "ゥ", "ヴ")
            cycle("エ", "ェ")
            cycle("オ", "ォ")
            cycle("ヤ", "ャ")
            cycle("ユ", "ュ")
            cycle("ヨ", "ョ")
            cycle("ワ", "ヮ")
        }

        private val MODIFIER_DAKUTEN_MAP: Map<String, String> = mapOf(
            "う" to "ゔ", "ぅ" to "ゔ", "ゔ" to "ゔ",
            "か" to "が", "が" to "が", "ヵ" to "が",
            "き" to "ぎ", "ぎ" to "ぎ",
            "く" to "ぐ", "ぐ" to "ぐ",
            "け" to "げ", "げ" to "げ", "ヶ" to "げ",
            "こ" to "ご", "ご" to "ご",
            "さ" to "ざ", "ざ" to "ざ",
            "し" to "じ", "じ" to "じ",
            "す" to "ず", "ず" to "ず",
            "せ" to "ぜ", "ぜ" to "ぜ",
            "そ" to "ぞ", "ぞ" to "ぞ",
            "た" to "だ", "だ" to "だ",
            "ち" to "ぢ", "ぢ" to "ぢ",
            "つ" to "づ", "っ" to "づ", "づ" to "づ",
            "て" to "で", "で" to "で",
            "と" to "ど", "ど" to "ど",
            "は" to "ば", "ば" to "ば", "ぱ" to "ば",
            "ひ" to "び", "び" to "び", "ぴ" to "び",
            "ふ" to "ぶ", "ぶ" to "ぶ", "ぷ" to "ぶ",
            "へ" to "べ", "べ" to "べ", "ぺ" to "べ",
            "ほ" to "ぼ", "ぼ" to "ぼ", "ぽ" to "ぼ",
            "ウ" to "ヴ", "ゥ" to "ヴ", "ヴ" to "ヴ",
            "カ" to "ガ", "ガ" to "ガ", "ヵ" to "ガ",
            "キ" to "ギ", "ギ" to "ギ",
            "ク" to "グ", "グ" to "グ",
            "ケ" to "ゲ", "ゲ" to "ゲ", "ヶ" to "ゲ",
            "コ" to "ゴ", "ゴ" to "ゴ",
            "サ" to "ザ", "ザ" to "ザ",
            "シ" to "ジ", "ジ" to "ジ",
            "ス" to "ズ", "ズ" to "ズ",
            "セ" to "ゼ", "ゼ" to "ゼ",
            "ソ" to "ゾ", "ゾ" to "ゾ",
            "タ" to "ダ", "ダ" to "ダ",
            "チ" to "ヂ", "ヂ" to "ヂ",
            "ツ" to "ヅ", "ッ" to "ヅ", "ヅ" to "ヅ",
            "テ" to "デ", "デ" to "デ",
            "ト" to "ド", "ド" to "ド",
            "ハ" to "バ", "バ" to "バ", "パ" to "バ",
            "ヒ" to "ビ", "ビ" to "ビ", "ピ" to "ビ",
            "フ" to "ブ", "ブ" to "ブ", "プ" to "ブ",
            "ヘ" to "ベ", "ベ" to "ベ", "ペ" to "ベ",
            "ホ" to "ボ", "ボ" to "ボ", "ポ" to "ボ"
        )

        private val MODIFIER_HANDAKUTEN_MAP: Map<String, String> = mapOf(
            "は" to "ぱ", "ば" to "ぱ", "ぱ" to "ぱ",
            "ひ" to "ぴ", "び" to "ぴ", "ぴ" to "ぴ",
            "ふ" to "ぷ", "ぶ" to "ぷ", "ぷ" to "ぷ",
            "へ" to "ぺ", "べ" to "ぺ", "ぺ" to "ぺ",
            "ほ" to "ぽ", "ぼ" to "ぽ", "ぽ" to "ぽ",
            "ハ" to "パ", "バ" to "パ", "パ" to "パ",
            "ヒ" to "ピ", "ビ" to "ピ", "ピ" to "ピ",
            "フ" to "プ", "ブ" to "プ", "プ" to "プ",
            "ヘ" to "ペ", "ベ" to "ペ", "ペ" to "ペ",
            "ホ" to "ポ", "ボ" to "ポ", "ポ" to "ポ"
        )
    }
}
