/*
 * SPDX-FileCopyrightText: 2015 David Edmundson <kde@davidedmundson.co.uk>
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */
package org.kde.kdeconnect.plugins.mousepad

import android.view.KeyEvent
import android.view.inputmethod.BaseInputConnection

internal class KeyInputConnection(private val view: KeyListenerView, fullEditor: Boolean) :
    BaseInputConnection(view, fullEditor) {

    override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean {
        view.sendChars(text)
        // Committing replaces any composing text, which was never sent
        editable?.clear()
        return true
    }

    // Voice input shows partial results as composing text and then finishes it instead of
    // committing it, so send whatever is being composed at that point.
    override fun finishComposingText(): Boolean {
        val content = editable ?: return super.finishComposingText()
        val start = getComposingSpanStart(content)
        val end = getComposingSpanEnd(content)
        if (start != -1 && end != -1 && start != end) {
            view.sendChars(content.subSequence(minOf(start, end), maxOf(start, end)))
        }
        super.finishComposingText()
        content.clear()
        return true
    }

    // Keyboards that track the text they committed delete it with deleteSurroundingText()
    // instead of sending KEYCODE_DEL. Nothing is stored locally, so forward it as key presses.
    override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
        repeat(beforeLength) { view.sendSpecialKey(KeyEvent.KEYCODE_DEL) }
        repeat(afterLength) { view.sendSpecialKey(KeyEvent.KEYCODE_FORWARD_DEL) }
        return true
    }

    override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean =
        deleteSurroundingText(beforeLength, afterLength)

}
