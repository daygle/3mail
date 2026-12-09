package com.threemail.android.data.crypto

import android.util.Log
import com.threemail.android.data.remote.imap.ImapClientFactory
import com.threemail.android.data.repository.AccountRepository
import com.threemail.android.domain.model.Account
import com.threemail.android.domain.model.AccountType
import com.threemail.android.domain.model.MailFolder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton
import javax.mail.internet.InternetAddress

/**
 * Inbound Autocrypt-key learner (Autocrypt Level 1 / RFC 8180-style header
 * exchange). After a [com.threemail.android.sync.MailSyncWorker] pass lands
 * new INBOX UIDs, we fetch just their `From` and `Autocrypt` header fields,
 * parse the Autocrypt header via [AutocryptHeader.parse], and merge the
 * resolved keydata into the per-account peer-key cache so the next compose
 * skips the WKD round-trip.
 *
 * # Trust rules
 *
 * These headers arrive in unauthenticated, attacker-controllable mail, and a
 * cached key decides who can read later "encrypted" mail, so a key is only
 * learned when:
 *
 * - the message has exactly one `From` address, and the header's `addr=`
 *   equals it (a stranger can't announce a key for someone else's address);
 * - exactly one valid `Autocrypt` header for that sender is present
 *   (several are ambiguous and are all ignored, as the spec requires);
 * - it is an `Autocrypt` header, never `Autocrypt-Gossip`: gossip is only
 *   meaningful inside an encrypted, signed payload, and these are the outer,
 *   unprotected headers.
 *
 * Entries are first-wins: an existing cache entry (possibly a manual import,
 * which outranks anything learned from mail) is never overwritten - unless
 * it no longer parses as a key, in which case it's useless and is replaced.
 *
 * Only IMAP is handled here: the header fetch is IMAP-specific, so keeping it
 * out of [com.threemail.android.data.remote.MailRemote] avoids stubbing it
 * for Gmail / POP3. Failures are logged and never abort a sync.
 */
@Singleton
class AutocryptLearner @Inject constructor(
    private val accountRepository: AccountRepository,
    private val imapClientFactory: ImapClientFactory
) {

    /**
     * Outcome of a single learn pass: how many addresses were written to the
     * cache, and how many of the requested UIDs the server returned headers for.
     */
    data class LearnOutcome(
        val newKeysLearned: Int,
        val uidsInspected: Int
    )

    /**
     * Learn peer keys from the Autocrypt headers of [uids] in [folder].
     * Total: header-fetch failures and malformed headers are logged and
     * skipped; only a failure to persist the merged cache is returned as
     * [Result.failure].
     */
    suspend fun learnFrom(
        account: Account,
        folder: MailFolder,
        uids: List<Long>
    ): Result<LearnOutcome> = withContext(Dispatchers.IO) {
        val validUids = uids.filter { it > 0L }
        if (account.accountType != AccountType.IMAP || validUids.isEmpty()) {
            return@withContext Result.success(LearnOutcome(newKeysLearned = 0, uidsInspected = 0))
        }

        val headersByUid = imapClientFactory.create(account)
            .fetchHeaderFields(folder.serverId, validUids, listOf(FROM, AUTOCRYPT))
            .getOrElse { e ->
                Log.w(TAG, "Autocrypt header fetch failed on ${account.email}: ${e.message}")
                return@withContext Result.success(LearnOutcome(newKeysLearned = 0, uidsInspected = 0))
            }

        val existingKeys = accountRepository.loadAutocryptPeerKeys(account.id)
        val passAdditions = LinkedHashMap<String, String>()
        for (uid in validUids) {
            val headers = headersByUid[uid] ?: continue
            val learned = keyFromHeaders(headers) ?: continue
            if (learned.email in passAdditions) continue
            val existing = existingKeys[learned.email]
            if (existing != null && PgpEngine.parsePublicKeyRing(existing) != null) continue
            passAdditions[learned.email] = learned.keyDataBase64
            Log.d(TAG, "Learned Autocrypt key for ${learned.email} (uid=$uid, account=${account.id})")
        }

        if (passAdditions.isNotEmpty()) {
            val merged = LinkedHashMap(existingKeys).apply { putAll(passAdditions) }
            runCatching {
                accountRepository.replaceAutocryptPeerKeys(account.id, merged)
            }.onFailure { e ->
                Log.e(TAG, "Failed to persist merged peerKeys for ${account.email}", e)
                return@withContext Result.failure(e)
            }
        }

        Result.success(
            LearnOutcome(newKeysLearned = passAdditions.size, uidsInspected = headersByUid.size)
        )
    }

    companion object {
        private const val TAG = "AutocryptLearner"
        private const val FROM = "From"
        private const val AUTOCRYPT = "Autocrypt"

        /**
         * The key one message announces for its own sender, or null when the
         * headers don't satisfy the trust rules in the class KDoc. [headers]
         * maps a header name to its unfolded values.
         */
        internal fun keyFromHeaders(headers: Map<String, List<String>>): AutocryptHeader.Parsed? {
            val fromAddresses = headers[FROM].orEmpty().flatMap { value ->
                runCatching { InternetAddress.parseHeader(value, false).toList() }.getOrDefault(emptyList())
            }
            val sender = fromAddresses.singleOrNull()?.address?.trim()?.lowercase() ?: return null
            return headers[AUTOCRYPT].orEmpty()
                .mapNotNull(AutocryptHeader::parse)
                .filter { it.email == sender }
                .singleOrNull()
        }
    }
}
