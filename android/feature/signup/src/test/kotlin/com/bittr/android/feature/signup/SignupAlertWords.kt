package com.bittr.android.feature.signup

// SignupAlert compares by identity; tests compare what it says.
internal fun SignupAlert?.words() = this?.let { Triple(title, message, tag) }
