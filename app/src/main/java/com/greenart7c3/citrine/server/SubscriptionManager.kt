package com.greenart7c3.citrine.server

import com.greenart7c3.citrine.Citrine
import com.greenart7c3.citrine.logs.Log
import com.greenart7c3.citrine.server.nip29.GroupManager
import kotlin.time.measureTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit

@OptIn(DelicateCoroutinesApi::class)
class SubscriptionManager(
    val subscription: Subscription,
    private val reportOutOfMemory: (OutOfMemoryError) -> Unit,
) {
    /**
     * Answers the subscription's filters in its own scope. An `OutOfMemoryError` in one
     * request must not take the whole relay down: the process would die and every other
     * client would lose its subscription. Instead a copyable diagnostics report is cached,
     * the client is told why, and only this subscription stops.
     */
    suspend fun execute() {
        subscription.scope.launch(Dispatchers.IO) {
            if (subscription.connection.session.outgoing.isClosedForSend) {
                EventSubscription.close(subscription.connection, subscription.id)
                Log.d(Citrine.TAG, "cancelling subscription isClosedForSend: ${subscription.id}")
                return@launch
            }

            if (subscription.count) {
                executeCount()
                return@launch
            }

            subscription.connection.historyQueryLock.withLock {
                for (filter in subscription.filters) {
                    if (sendClosedIfDenied(filter)) return@launch

                    try {
                        val time = measureTime {
                            EventRepository.subscribe(
                                subscription,
                                filter,
                            )
                        }
                        Log.d(Citrine.TAG, "Subscription (${EventSubscription.count()}) ${subscription.id} took $time to execute $filter")
                    } catch (e: OutOfMemoryError) {
                        failForOutOfMemory(e)
                        return@launch
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e

                        Log.d(Citrine.TAG, "Error reading data from database $filter", e)
                        subscription.connection.send(
                            NoticeResult.invalid("Error reading data from database").toJson(),
                        )
                    }
                }

                subscription.connection.send(EOSE(subscription.id).toJson())
            }
        }
    }

    // NIP-45 (https://github.com/nostr-protocol/nips/blob/master/45.md): filters are OR'd into a single count result, with no EOSE.
    private suspend fun executeCount() {
        subscription.connection.historyQueryLock.withLock {
            var total = 0
            for (filter in subscription.filters) {
                if (sendClosedIfDenied(filter)) return

                try {
                    total += countFilter(filter)
                } catch (e: OutOfMemoryError) {
                    failForOutOfMemory(e)
                    return
                } catch (e: Exception) {
                    if (e is CancellationException) throw e

                    Log.d(Citrine.TAG, "Error reading data from database $filter", e)
                    subscription.connection.send(
                        NoticeResult.invalid("Error reading data from database").toJson(),
                    )
                    return
                }
            }

            subscription.connection.send("[\"COUNT\",${subscription.escapedId},{\"count\":$total}]")
        }
    }

    private suspend fun countFilter(filter: EventFilter): Int {
        val unauthenticated = subscription.connection.users.isEmpty()
        val needsPerEventGate = GroupManager.hasPrivateGroups() ||
            (!unauthenticated && AuthGate.filterCouldMatchPrivateEvents(filter))
        return if (needsPerEventGate) {
            var count = 0
            EventRepository.batchedQuery(
                subscription.appDatabase,
                filter,
                null,
                excludePrivateKinds = unauthenticated,
            ) { batch ->
                count += batch.count {
                    AuthGate.canRead(it, subscription.connection)
                }
            }
            count
        } else {
            EventRepository.queryPermits.withPermit {
                EventRepository.countQuery(
                    subscription.appDatabase,
                    filter,
                    excludePrivateKinds = unauthenticated,
                )
            }
        }
    }

    private suspend fun sendClosedIfDenied(filter: EventFilter): Boolean = when (AuthGate.check(filter, subscription.connection)) {
        AuthGate.Denial.AUTH_REQUIRED -> {
            Log.d(Citrine.TAG, "cancelling subscription auth-required: ${subscription.id}")
            subscription.connection.send(ClosedResult.required(subscription.id).toJson())
            EventSubscription.close(subscription.connection, subscription.id)
            true
        }
        AuthGate.Denial.RESTRICTED -> {
            Log.d(Citrine.TAG, "cancelling subscription restricted: ${subscription.id} filter: $filter authed users: ${subscription.connection.users}")
            subscription.connection.send(ClosedResult.restricted(subscription.id).toJson())
            EventSubscription.close(subscription.connection, subscription.id)
            true
        }
        null -> false
    }

    private suspend fun failForOutOfMemory(e: OutOfMemoryError) {
        Log.e(Citrine.TAG, "Out of memory answering subscription ${subscription.id}", e)
        runCatching { reportOutOfMemory(e) }
        runCatching {
            subscription.connection.send(
                ClosedResult(subscription.id, "error: relay out of memory").toJson(),
            )
        }
        EventSubscription.close(subscription.connection, subscription.id)
    }
}
