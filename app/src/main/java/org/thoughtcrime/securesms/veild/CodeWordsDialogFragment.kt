/*
 * Veil'd changes to Molly. SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.veild

import android.app.Dialog
import android.content.DialogInterface
import android.os.Bundle
import android.text.InputType
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.os.bundleOf
import androidx.fragment.app.DialogFragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import org.signal.core.models.recipients.RecipientId
import org.signal.core.util.dp
import org.thoughtcrime.securesms.R

/**
 * Sets or removes the code words for a one-to-one chat. Both people must enter the same words.
 */
class CodeWordsDialogFragment : DialogFragment() {

  companion object {
    private const val ARG_RECIPIENT = "recipient_id"

    @JvmStatic
    fun create(recipientId: RecipientId): CodeWordsDialogFragment {
      return CodeWordsDialogFragment().apply { arguments = bundleOf(ARG_RECIPIENT to recipientId.serialize()) }
    }
  }

  private lateinit var dialog: AlertDialog
  private lateinit var clearLayout: TextInputLayout
  private lateinit var duressLayout: TextInputLayout
  private lateinit var recipientId: RecipientId

  override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
    recipientId = RecipientId.from(requireArguments().getString(ARG_RECIPIENT)!!)
    val existing = CodeWords.get(recipientId)

    val container = LinearLayout(requireContext()).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(24.dp, 8.dp, 24.dp, 0)
    }

    clearLayout = field(R.string.VeildCodeWords__clear_words_hint)
    duressLayout = field(R.string.VeildCodeWords__duress_word_hint)
    clearLayout.helperText = getString(R.string.VeildCodeWords__clear_words_helper)
    container.addView(clearLayout)
    container.addView(duressLayout)

    val builder = MaterialAlertDialogBuilder(requireContext())
      .setTitle(R.string.VeildCodeWords__title)
      .setMessage(R.string.VeildCodeWords__explanation)
      .setView(container)
      .setPositiveButton(R.string.VeildCodeWords__save, null)
      .setNegativeButton(android.R.string.cancel, null)

    if (existing != null) {
      builder.setNeutralButton(R.string.VeildCodeWords__remove, null)
    }

    dialog = builder.create()
    return dialog
  }

  private fun field(hintRes: Int): TextInputLayout {
    val layout = TextInputLayout(requireContext())
    layout.hint = getString(hintRes)
    val input = TextInputEditText(layout.context)
    input.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
    layout.addView(input, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    layout.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = 8.dp }
    return layout
  }

  override fun onResume() {
    super.onResume()
    dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener { onSave() }
    dialog.getButton(DialogInterface.BUTTON_NEUTRAL)?.setOnClickListener {
      CodeWords.remove(recipientId)
      Toast.makeText(requireContext(), R.string.VeildCodeWords__removed, Toast.LENGTH_SHORT).show()
      dismissAllowingStateLoss()
    }
  }

  private fun onSave() {
    clearLayout.error = null
    duressLayout.error = null

    val clear = (clearLayout.editText?.text?.toString() ?: "")
      .split(Regex("[\\s,]+"))
      .map(CodeWords::normalize)
      .filter { it.isNotEmpty() }
      .distinct()
    val duress = CodeWords.normalize(duressLayout.editText?.text?.toString() ?: "")

    when {
      clear.isEmpty() || clear.size > CodeWords.MAX_CLEAR || clear.any { !CodeWords.isValidWord(it) } -> {
        clearLayout.error = getString(R.string.VeildCodeWords__clear_words_error)
        return
      }
      !CodeWords.isValidWord(duress) || duress.contains(' ') -> {
        duressLayout.error = getString(R.string.VeildCodeWords__duress_word_error)
        return
      }
      duress in clear -> {
        duressLayout.error = getString(R.string.VeildCodeWords__duress_differs_error)
        return
      }
    }

    CodeWords.set(recipientId, clear, duress)
    Toast.makeText(requireContext(), R.string.VeildCodeWords__saved, Toast.LENGTH_LONG).show()
    dismissAllowingStateLoss()
  }
}
