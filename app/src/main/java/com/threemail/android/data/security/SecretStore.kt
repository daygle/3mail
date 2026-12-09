package com.threemail.android.data.security

/**
 * Small named-secret store for credentials that are not a mail account's
 * password (e.g. a CalDAV source's password). Implemented by
 * [CredentialStore] (Android Keystore AES/GCM); an interface so plain JVM
 * tests can supply an in-memory map instead of the Keystore.
 */
interface SecretStore {
    /** Persist [value] under [name]; null or empty removes it. */
    fun saveSecret(name: String, value: String?)

    fun getSecret(name: String): String?

    fun deleteSecret(name: String)
}
