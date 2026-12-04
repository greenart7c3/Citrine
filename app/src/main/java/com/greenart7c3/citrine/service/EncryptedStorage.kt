package com.greenart7c3.citrine.service

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.greenart7c3.citrine.Citrine
import com.greenart7c3.citrine.logs.Log
import java.io.IOException
import java.security.GeneralSecurityException

object EncryptedStorage {
    private const val PREFERENCES_NAME = "secret_keeper"

    @Suppress("DEPRECATION")
    fun preferences(context: Context): EncryptedSharedPreferences = try {
        openPreferences(context)
    } catch (e: GeneralSecurityException) {
        recoverCorruptedPreferences(context, e)
    } catch (e: IOException) {
        recoverCorruptedPreferences(context, e)
    }

    @Suppress("DEPRECATION")
    private fun recoverCorruptedPreferences(context: Context, cause: Exception): EncryptedSharedPreferences {
        Log.e(Citrine.TAG, "Resetting unreadable encrypted preferences after keystore failure", cause)
        context.deleteSharedPreferences(PREFERENCES_NAME)
        return openPreferences(context)
    }

    @Suppress("DEPRECATION")
    private fun openPreferences(context: Context): EncryptedSharedPreferences {
        val masterKey: MasterKey =
            MasterKey.Builder(context, MasterKey.DEFAULT_MASTER_KEY_ALIAS)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()

        return EncryptedSharedPreferences.create(
            context,
            PREFERENCES_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        ) as EncryptedSharedPreferences
    }
}
