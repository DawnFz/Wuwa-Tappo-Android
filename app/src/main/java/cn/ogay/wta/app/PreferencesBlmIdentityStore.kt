package cn.ogay.wta.app

import android.content.Context
import androidx.core.content.edit
import cn.ogay.wta.core.network.BlmIdentityStore

class PreferencesBlmIdentityStore(context: Context) : BlmIdentityStore {
    private val preferences = context.applicationContext.getSharedPreferences(
        "wta_blm_identity",
        Context.MODE_PRIVATE,
    )

    override fun cid(): String? = preferences.getString(KEY_CID, null)

    override fun storeCid(cid: String) {
        preferences.edit { putString(KEY_CID, cid) }
    }

    private companion object {
        const val KEY_CID = "cid"
    }
}
