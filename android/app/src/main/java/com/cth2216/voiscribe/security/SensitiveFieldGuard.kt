package com.cth2216.voiscribe.security

import android.text.InputType

/**
 * Blocks floating overlay display and automatic text injection on password inputs
 * and sensitive banking, payment, authentication, and password manager apps.
 */
object SensitiveFieldGuard {

    val DEFAULT_BLOCKED_PACKAGES: Set<String> = linkedSetOf(
        // Korean major banks & fintech
        "com.kbstar.kbbank",
        "com.shinhan.sbanking",
        "com.wooribank.smart.npib",
        "com.kebhana.hanapush",
        "com.hanabank.ebk.channel.android.hananbank",
        "nh.smart.banking",
        "com.ibk.android.ionebank",
        "com.kakaobank.channel",
        "viva.republica.toss",
        "com.kbankwith.smartbank",
        "com.epost.psf.sdsi",
        "com.kfcc.fbank",
        "com.sc.android.mobilebanking",
        // Korean cards & payment
        "com.shcard.smartpay",
        "com.kbcard.cxh.appcard",
        "com.hyundaicard.appcard",
        "kr.co.samsungcard.mpocket",
        "com.hanaskcard.paycla",
        "com.lcacApp",
        "com.kakaopay.app",
        "com.naverfin.payapp",
        "com.samsung.android.spay",
        // PASS & Samsung Pass
        "com.sktelecom.tauth",
        "com.kt.ktauth",
        "com.lguplus.smartotp",
        "com.samsung.android.samsungpass",
        "com.samsung.android.authfw",
        // Password managers & authenticators
        "com.onepassword.android",
        "com.agilebits.onepassword",
        "com.x8bit.bitwarden",
        "com.google.android.apps.authenticator2",
        "com.azure.authenticator",
        "keepass2android.keepass2android",
    )

    fun isPasswordInputType(inputType: Int): Boolean {
        if (inputType == InputType.TYPE_NULL) return false
        val klass = inputType and InputType.TYPE_MASK_CLASS
        val variation = inputType and InputType.TYPE_MASK_VARIATION
        return when (klass) {
            InputType.TYPE_CLASS_TEXT -> variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
            InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
            else -> false
        }
    }

    fun isBlockedPackage(
        packageName: String?,
        blockedPackages: Set<String> = DEFAULT_BLOCKED_PACKAGES,
    ): Boolean {
        val pkg = packageName?.trim()?.lowercase().orEmpty()
        if (pkg.isEmpty()) return false
        return blockedPackages.any { it.trim().lowercase() == pkg }
    }

    fun shouldBlock(
        packageName: String?,
        isPasswordNode: Boolean,
        inputType: Int,
        blockedPackages: Set<String> = DEFAULT_BLOCKED_PACKAGES,
    ): Boolean {
        if (isPasswordNode) return true
        if (isPasswordInputType(inputType)) return true
        if (isBlockedPackage(packageName, blockedPackages)) return true
        return false
    }
}
