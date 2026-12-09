package com.threemail.android.data.repository

import com.threemail.android.data.security.SecretStore

/** Map-backed [SecretStore] for plain JVM tests (no Android Keystore). */
class InMemorySecretStore : SecretStore {
    val secrets = mutableMapOf<String, String>()

    override fun saveSecret(name: String, value: String?) {
        if (value.isNullOrEmpty()) secrets.remove(name) else secrets[name] = value
    }

    override fun getSecret(name: String): String? = secrets[name]

    override fun deleteSecret(name: String) {
        secrets.remove(name)
    }
}
