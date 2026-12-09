package com.threemail.android.data.crypto

import android.content.Context
import android.util.Log
import com.threemail.android.data.repository.AccountRepository
import com.threemail.android.data.security.SecretStore
import com.threemail.android.domain.model.Account
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.ByteArrayInputStream
import java.io.File
import java.security.SecureRandom
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.bouncycastle.openpgp.PGPPublicKey
import org.bouncycastle.openpgp.PGPSecretKeyRing
import org.bouncycastle.openpgp.PGPUtil
import org.bouncycastle.openpgp.operator.jcajce.JcaKeyFingerprintCalculator
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Verification outcome of a decrypted/verified message's signature. Returned by
 * [OpenPgpController.decryptAndVerify] so the message-detail screen can show
 * the right status badge (verified / unverified / key-missing / invalid).
 */
enum class SignatureStatus { NONE, VALID, UNVERIFIED, KEY_MISSING, INVALID }

/** Result of an OpenPGP operation run by [OpenPgpController]. */
sealed interface PgpResult {
    data class Success(
        val data: ByteArray,
        val signature: SignatureStatus = SignatureStatus.NONE,
        val signerUserId: String? = null
    ) : PgpResult

    data class Error(val message: String) : PgpResult
}

/**
 * In-app, Bouncy Castle-backed OpenPGP controller. Replaces the prior
 * OpenKeychain-brokered implementation: the upstream artifact
 * `org.openintents.openpgp:openpgp-api` hasn't shipped a public release since
 * 2014, and brokering to OpenKeychain required the user's device to have it
 * installed.
 *
 * The cipher pipeline itself lives in [PgpEngine] (pure BC, no Android
 * dependencies, exercised directly by the JVM round-trip test); this class
 * owns everything stateful around it:
 *
 *  - **Key material.** Each account gets an Ed25519 (sign) + X25519
 *    (encrypt) keyring generated lazily on first use and stored as two
 *    armoured files in the app's private files dir. The secret ring is
 *    S2K-wrapped with a random per-account passphrase that is itself stored
 *    encrypted under an Android Keystore key ([SecretStore]), so a copy of
 *    the `pgp/` dir alone (it is also excluded from backups and from the
 *    FileProvider paths) does not expose the secret key. Rings written by
 *    older builds under the fixed [LEGACY_PASSPHRASE] are re-wrapped on
 *    first use.
 *  - **Account binding.** Every operation takes the account it acts for:
 *    the sending account signs/encrypts, the receiving account decrypts.
 *    (An earlier version pinned the first account for the process
 *    lifetime, which signed mail from a second account with the first
 *    account's key.)
 *  - **Autocrypt advertisement.** [autocryptHeaderValue] renders the
 *    account's public key as an RFC 8180 `Autocrypt:` header value so
 *    outbound mail advertises the key peers need to reply encrypted
 *    ([com.threemail.android.sync.SendMailWorker] attaches it).
 *
 * Recipient-key discovery (Autocrypt cache + WKD) and the RFC 3156
 * envelope live one level up in [MailPgpOutbound] / [PgpMimeBuilder].
 */
@Singleton
class OpenPgpController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val accountRepository: AccountRepository,
    private val secretStore: SecretStore
) {

    /** An account's own secret ring plus the passphrase that unlocks it. */
    private class OwnKey(val ring: PGPSecretKeyRing, val passphrase: CharArray)

    /**
     * Sign the [plain] bytes with [accountId]'s master key, then encrypt the
     * signed stream to the account's own encryption subkey plus every key in
     * [recipientKeys]. Returns the ASCII-armoured cipher in
     * [PgpResult.Success.data].
     */
    suspend fun signAndEncrypt(
        accountId: Long,
        plain: ByteArray,
        recipientKeys: List<PGPPublicKey>,
        hiddenRecipientKeys: List<PGPPublicKey> = emptyList()
    ): PgpResult = runCatching {
        val account = requireAccount(accountId)
        val own = ensureSecretKeyRing(account.id, account.email)
        PgpResult.Success(
            PgpEngine.signAndEncrypt(own.ring, own.passphrase, plain, recipientKeys, hiddenRecipientKeys)
        )
    }.getOrElse { e ->
        Log.e(TAG, "signAndEncrypt failed", e)
        PgpResult.Error(e.exceptionMessage())
    }

    /**
     * Decrypt an armoured PGP MESSAGE with [accountId]'s keys (the account
     * that received it) and verify any embedded signature. Multi-recipient
     * aware - the engine walks the wire body's encrypted-data list until an
     * entry we hold a key for is found. The account's Autocrypt peer-key
     * cache rides along so peer-signed mail verifies against the signer's
     * cached key instead of reporting "key missing".
     */
    suspend fun decryptAndVerify(accountId: Long, cipher: ByteArray): PgpResult =
        withContext(Dispatchers.IO) {
            runCatching {
                val account = requireAccount(accountId)
                val own = ensureSecretKeyRing(account.id, account.email)
                val peerRings = accountRepository.loadAutocryptPeerKeys(account.id)
                    .values
                    .mapNotNull(PgpEngine::parsePublicKeyRing)
                val outcome = PgpEngine.decryptAndVerify(
                    own.ring, own.passphrase, cipher, peerRings
                )
                PgpResult.Success(outcome.plain, outcome.signature, outcome.signerUserId)
            }.getOrElse { e ->
                Log.e(TAG, "decryptAndVerify failed", e)
                PgpResult.Error(e.exceptionMessage())
            }
        }

    /**
     * RFC 8180 `Autocrypt:` header value advertising [accountId]'s public
     * key (`addr=`, `prefer-encrypt=mutual`, `keydata=` as raw base64 of the
     * binary transferable public key). Null when key material can't be
     * resolved - callers just skip the header.
     */
    suspend fun autocryptHeaderValue(accountId: Long): String? = runCatching {
        val account = requireAccount(accountId)
        val publicRing = PgpEngine.publicKeyRingOf(ensureSecretKeyRing(account.id, account.email).ring)
        val keyData = java.util.Base64.getEncoder().encodeToString(publicRing.encoded)
        "addr=${account.email.lowercase()}; prefer-encrypt=mutual; keydata=$keyData"
    }.getOrElse { e ->
        Log.w(TAG, "autocryptHeaderValue unavailable: ${e.message}")
        null
    }

    // ── Key management (account-settings UI surface) ──────────────────

    /** Formatted fingerprint of the account's own master key (generating
     *  the keyring on first call if the account doesn't have one yet). */
    suspend fun ownKeyFingerprint(accountId: Long, email: String): String? = runCatching {
        PgpEngine.fingerprintOf(ensureSecretKeyRing(accountId, email).ring)
    }.getOrElse { e ->
        Log.w(TAG, "ownKeyFingerprint unavailable: ${e.message}")
        null
    }

    /**
     * The cached peer keys for [accountId] as `email -> formatted
     * fingerprint` (null fingerprint = cached keydata failed to decode,
     * shown as unparseable so the user knows to re-import).
     */
    suspend fun peerKeyFingerprints(accountId: Long): Map<String, String?> =
        accountRepository.loadAutocryptPeerKeys(accountId).mapValues { (_, keyData) ->
            PgpEngine.parsePublicKeyRing(keyData)?.let(PgpEngine::fingerprintOf)
        }

    /**
     * Manually import a peer public key (ASCII-armoured or raw base64)
     * for [email]. Validates that the keydata decodes and carries an
     * encryption-capable key, then stores it - REPLACING any cached
     * Autocrypt entry: a manual import is the highest-trust source, and
     * [AutocryptLearner] never overwrites existing entries, so the
     * imported key stays authoritative. Returns the formatted
     * fingerprint for the confirmation UI.
     */
    suspend fun importPeerKey(accountId: Long, email: String, keyData: String): Result<String> =
        runCatching {
            val ring = PgpEngine.parsePublicKeyRing(keyData)
                ?: error("Key data did not decode into an OpenPGP public key")
            PgpEngine.encryptionKeyOf(ring)
                ?: error("Key has no encryption-capable (sub)key")
            val cache = accountRepository.loadAutocryptPeerKeys(accountId)
            val merged = LinkedHashMap(cache).apply {
                put(email.trim().lowercase(), keyData.trim())
            }
            accountRepository.replaceAutocryptPeerKeys(accountId, merged)
            PgpEngine.fingerprintOf(ring)
        }

    /** Remove the cached key for [email] from [accountId]'s peer cache. */
    suspend fun removePeerKey(accountId: Long, email: String): Result<Unit> = runCatching {
        val cache = accountRepository.loadAutocryptPeerKeys(accountId)
        val merged = LinkedHashMap(cache).apply { remove(email.trim().lowercase()) }
        accountRepository.replaceAutocryptPeerKeys(accountId, merged)
    }

    /**
     * WKD export of the account's own public key: the binary (non-armoured)
     * transferable public key plus the zbase32 `hu/` filename the WKD spec
     * derives from the lowercased local-part. The caller writes the bytes
     * to a file named [WkdExport.fileName] and uploads it to
     * `https://<domain>/.well-known/openpgpkey/hu/<fileName>` (direct
     * method) - that's all a client can do without controlling the domain.
     */
    data class WkdExport(val fileName: String, val wellKnownPath: String, val keyBytes: ByteArray)

    suspend fun wkdExport(accountId: Long, email: String): WkdExport? = runCatching {
        val at = email.lastIndexOf('@')
        require(at > 0 && at < email.length - 1) { "Not an email address: $email" }
        val local = email.substring(0, at).lowercase()
        val domain = email.substring(at + 1).lowercase()
        val hash = ZBase32.encode(
            java.security.MessageDigest.getInstance("SHA-1")
                .digest(local.toByteArray(Charsets.UTF_8))
        )
        val ring = ensureSecretKeyRing(accountId, email).ring
        WkdExport(
            fileName = hash,
            wellKnownPath = "https://$domain/.well-known/openpgpkey/hu/$hash",
            keyBytes = PgpEngine.publicKeyRingOf(ring).encoded
        )
    }.getOrElse { e ->
        Log.w(TAG, "wkdExport unavailable: ${e.message}")
        null
    }

    /**
     * Pull the existing keyring off disk for [accountId] or generate a
     * fresh Ed25519+X25519 pair via [PgpEngine.generateSecretKeyRing] and
     * persist both halves as armoured files. [email] becomes the ring's
     * user-id so exported keys (Autocrypt / WKD upload) identify the
     * mailbox.
     */
    // Synchronized: two concurrent first uses (e.g. two sends) must not both
    // generate - or both re-wrap - the account's ring.
    @Synchronized
    private fun ensureSecretKeyRing(accountId: Long, email: String): OwnKey {
        val dir = File(context.filesDir, PGP_DIR).apply { mkdirs() }
        val sec = File(dir, "$accountId.sec.asc")
        val pub = File(dir, "$accountId.pub.asc")
        if (sec.exists()) {
            val ring = PGPSecretKeyRing(
                PGPUtil.getDecoderStream(ByteArrayInputStream(sec.readBytes())),
                JcaKeyFingerprintCalculator()
            )
            secretStore.getSecret(passphraseName(accountId))?.toCharArray()
                ?.takeIf { PgpEngine.canUnlock(ring, it) }
                ?.let { return OwnKey(ring, it) }
            val legacy = LEGACY_PASSPHRASE.toCharArray()
            check(PgpEngine.canUnlock(ring, legacy)) {
                "The stored OpenPGP key for this account cannot be unlocked"
            }
            // Ring from an older build (or a crash mid-migration): re-wrap it
            // under a fresh random passphrase.
            val passphrase = newPassphrase()
            val rewrapped = PgpEngine.rewrap(ring, legacy, passphrase)
            // Passphrase first, then the file: if we die in between, the old
            // file still opens with the legacy passphrase and we retry.
            secretStore.saveSecret(passphraseName(accountId), String(passphrase))
            writeAtomically(sec, PgpEngine.armor(rewrapped.encoded))
            return OwnKey(rewrapped, passphrase)
        }
        val passphrase = newPassphrase()
        val ring = PgpEngine.generateSecretKeyRing(
            userId = "$email <$email>",
            passphrase = passphrase
        )
        secretStore.saveSecret(passphraseName(accountId), String(passphrase))
        writeAtomically(sec, PgpEngine.armor(ring.encoded))
        writeAtomically(pub, PgpEngine.armor(PgpEngine.publicKeyRingOf(ring).encoded))
        return OwnKey(ring, passphrase)
    }

    private fun passphraseName(accountId: Long) = "pgp:$accountId"

    /** 256 random bits, base64url-encoded. */
    private fun newPassphrase(): CharArray {
        val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes).toCharArray()
    }

    /** Write via a temp file + rename so a crash never leaves a truncated ring. */
    private fun writeAtomically(target: File, text: String) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(target)) {
            target.delete()
            check(tmp.renameTo(target)) { "Could not write ${target.name}" }
        }
    }

    /**
     * Delete [accountId]'s own keyring files. Called when the account is
     * removed so its secret key does not outlive it on disk.
     */
    fun deleteKeyMaterial(accountId: Long) {
        val dir = File(context.filesDir, PGP_DIR)
        File(dir, "$accountId.sec.asc").delete()
        File(dir, "$accountId.pub.asc").delete()
        secretStore.deleteSecret(passphraseName(accountId))
    }

    private suspend fun requireAccount(accountId: Long): Account =
        accountRepository.getAccountById(accountId) ?: error("No account with id $accountId")

    private fun Throwable.exceptionMessage(): String = message ?: javaClass.simpleName

    companion object {
        private const val TAG = "OpenPgpController"
        private const val PGP_DIR = "pgp"
        /**
         * The constant S2K passphrase older builds wrapped every ring with.
         * Only used to open such a ring once, to re-wrap it.
         */
        private const val LEGACY_PASSPHRASE = "3mail-pgp-wrap-key-v1"
    }
}
