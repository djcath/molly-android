/*
 * Veil'd changes to Molly. SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.veild

import android.app.Dialog
import android.content.DialogInterface
import android.os.Bundle
import android.view.View
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.DialogFragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputLayout
import org.signal.core.util.concurrent.SignalExecutors
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.crypto.InvalidPassphraseException
import org.thoughtcrime.securesms.crypto.MasterSecretUtil
import java.util.Arrays

/**
 * Sets, replaces or removes the duress passphrase. The real passphrase is required first.
 */
class DuressPassphraseDialogFragment : DialogFragment() {

  companion object {
    private val TAG = Log.tag(DuressPassphraseDialogFragment::class.java)
  }

  private lateinit var dialog: AlertDialog
  private lateinit var currentLayout: TextInputLayout
  private lateinit var currentInput: EditText
  private lateinit var duressInput: EditText
  private lateinit var repeatInput: EditText
  private lateinit var contentView: View
  private lateinit var progressView: View

  private var enabled = false
  @Volatile private var busy = false

  override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
    enabled = DuressManager.isEnabled(requireContext())

    val view = layoutInflater.inflate(R.layout.change_passphrase_dialog_view, null)
    currentLayout = view.findViewById(R.id.passphrase_layout)
    currentInput = view.findViewById(R.id.passphrase_input)
    duressInput = view.findViewById(R.id.new_passphrase_input)
    repeatInput = view.findViewById(R.id.repeat_passphrase_input)
    contentView = view.findViewById(R.id.content_container)
    progressView = view.findViewById(R.id.progress_container)

    currentInput.hint = null
    duressInput.hint = null
    repeatInput.hint = null
    currentLayout.hint = getString(R.string.VeildDuress__current_passphrase)
    view.findViewById<TextInputLayout>(R.id.new_passphrase_layout).hint = getString(R.string.VeildDuress__duress_passphrase)
    view.findViewById<TextInputLayout>(R.id.repeat_passphrase_layout).hint = getString(R.string.VeildDuress__repeat_duress_passphrase)

    val builder = MaterialAlertDialogBuilder(requireContext())
      .setTitle(R.string.VeildDuress__title)
      .setMessage(if (enabled) R.string.VeildDuress__enabled_explanation else R.string.VeildDuress__disabled_explanation)
      .setView(view)
      .setPositiveButton(android.R.string.ok, null)
      .setNegativeButton(android.R.string.cancel, null)

    if (enabled) {
      builder.setNeutralButton(R.string.VeildDuress__remove, null)
    }

    dialog = builder.create()
    return dialog
  }

  override fun onResume() {
    super.onResume()
    // Handle clicks here so the dialog doesn't close before the work is done.
    dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener { onSet() }
    dialog.getButton(DialogInterface.BUTTON_NEUTRAL)?.setOnClickListener { onRemove() }
  }

  private fun entered(editText: EditText): CharArray {
    val text = editText.text ?: return CharArray(0)
    val out = CharArray(text.length)
    text.getChars(0, text.length, out, 0)
    return out
  }

  private fun showProgress(show: Boolean) {
    busy = show
    isCancelable = !show
    contentView.visibility = if (show) View.GONE else View.VISIBLE
    progressView.visibility = if (show) View.VISIBLE else View.GONE
    dialog.findViewById<TextView>(android.R.id.message)?.visibility = if (show) View.GONE else View.VISIBLE
    dialog.getButton(DialogInterface.BUTTON_POSITIVE).isEnabled = !show
    dialog.getButton(DialogInterface.BUTTON_NEGATIVE).isEnabled = !show
    dialog.getButton(DialogInterface.BUTTON_NEUTRAL)?.isEnabled = !show
  }

  private fun onSet() {
    if (busy) return
    val current = entered(currentInput)
    val duress = entered(duressInput)
    val repeat = entered(repeatInput)

    if (current.isEmpty()) {
      currentLayout.error = getString(R.string.PassphrasePromptActivity_invalid_passphrase_exclamation)
      return
    }
    if (duress.isEmpty()) {
      toast(R.string.PassphraseChangeActivity_enter_new_passphrase_exclamation)
      return
    }
    if (!duress.contentEquals(repeat)) {
      toast(R.string.PassphraseChangeActivity_passphrases_dont_match_exclamation)
      return
    }
    if (duress.contentEquals(current)) {
      toast(R.string.VeildDuress__same_as_real)
      return
    }
    Arrays.fill(repeat, 0.toChar())

    showProgress(true)
    val appContext = requireContext().applicationContext
    SignalExecutors.BOUNDED.execute {
      val result: Int? = try {
        // Confirms the person setting it knows the real passphrase.
        MasterSecretUtil.getMasterSecret(appContext, current).close()
        DuressManager.enable(appContext, duress)
        null
      } catch (e: InvalidPassphraseException) {
        R.string.PassphrasePromptActivity_invalid_passphrase_exclamation
      } catch (e: MasterSecretUtil.SameAsRealPassphraseException) {
        R.string.VeildDuress__same_as_real
      } catch (e: Exception) {
        Log.w(TAG, "Unable to set duress passphrase", e)
        R.string.VeildDuress__error
      } finally {
        Arrays.fill(current, 0.toChar())
        Arrays.fill(duress, 0.toChar())
      }

      activity?.runOnUiThread {
        if (!isAdded) return@runOnUiThread
        showProgress(false)
        when (result) {
          null -> {
            toast(R.string.VeildDuress__set)
            dismissAllowingStateLoss()
          }
          R.string.PassphrasePromptActivity_invalid_passphrase_exclamation -> currentLayout.error = getString(result)
          else -> toast(result)
        }
      }
    }
  }

  private fun onRemove() {
    if (busy) return
    val current = entered(currentInput)
    if (current.isEmpty()) {
      currentLayout.error = getString(R.string.PassphrasePromptActivity_invalid_passphrase_exclamation)
      return
    }

    showProgress(true)
    val appContext = requireContext().applicationContext
    SignalExecutors.BOUNDED.execute {
      val ok = try {
        MasterSecretUtil.getMasterSecret(appContext, current).close()
        DuressManager.disable(appContext)
        true
      } catch (e: InvalidPassphraseException) {
        false
      } catch (e: Exception) {
        Log.w(TAG, "Unable to remove duress passphrase", e)
        false
      } finally {
        Arrays.fill(current, 0.toChar())
      }

      activity?.runOnUiThread {
        if (!isAdded) return@runOnUiThread
        showProgress(false)
        if (ok) {
          toast(R.string.VeildDuress__removed)
          dismissAllowingStateLoss()
        } else {
          currentLayout.error = getString(R.string.PassphrasePromptActivity_invalid_passphrase_exclamation)
        }
      }
    }
  }

  private fun toast(resId: Int) {
    Toast.makeText(requireContext(), resId, Toast.LENGTH_SHORT).show()
  }
}
