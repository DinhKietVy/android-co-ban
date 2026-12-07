package com.example.filemanagementapp.login

import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.example.filemanagementapp.R
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText

object DeviceOtpDialogHelper {
    fun show(
        activity: AppCompatActivity,
        tempToken: String,
        serverMessage: String,
        email: String?,
        onVerify: (tempToken: String, otpCode: String, trustDevice: Boolean) -> Unit
    ) {
        val dialogView = activity.layoutInflater.inflate(R.layout.dialog_device_otp, null)
        val messageView = dialogView.findViewById<TextView>(R.id.otpDialogMessage)
        val emailView = dialogView.findViewById<TextView>(R.id.otpSentEmail)
        val otpEditText = dialogView.findViewById<TextInputEditText>(R.id.otpEditText)
        val trustCheckbox = dialogView.findViewById<MaterialCheckBox>(R.id.trustDeviceCheckbox)

        if (serverMessage.isNotBlank()) {
            messageView.text = serverMessage
        }
        if (!email.isNullOrBlank()) {
            emailView.text = activity.getString(R.string.login_otp_sent_to_email, email)
            emailView.visibility = View.VISIBLE
        } else {
            emailView.visibility = View.GONE
        }

        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.login_otp_dialog_title)
            .setView(dialogView)
            .setCancelable(false)
            .setPositiveButton(R.string.login_otp_verify_button) { _, _ ->
                onVerify(
                    tempToken,
                    otpEditText.text?.toString().orEmpty(),
                    trustCheckbox.isChecked
                )
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
