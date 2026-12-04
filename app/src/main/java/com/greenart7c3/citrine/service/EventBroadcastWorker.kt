package com.greenart7c3.citrine.service

import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.greenart7c3.citrine.Citrine
import com.greenart7c3.citrine.citrine
import com.greenart7c3.citrine.database.AppDatabase
import com.greenart7c3.citrine.database.toEvent
import com.greenart7c3.citrine.logs.Log
import com.greenart7c3.citrine.utils.isEligibleForExternalBroadcast
import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.relay.client.accessories.publishAndConfirm
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import com.vitorpamplona.quartz.nip65RelayList.AdvertisedRelayListEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class EventBroadcastWorker(
    context: android.content.Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            val eventId = inputData.getString("event_id")
            if (eventId == null) {
                Log.e(Citrine.TAG, "EventBroadcastWorker: event_id is null")
                return@withContext Result.failure()
            }

            val database = AppDatabase.getDatabase(applicationContext)
            val dbEvent = database.eventDao().getById(eventId)
            if (dbEvent == null) {
                Log.e(Citrine.TAG, "EventBroadcastWorker: Event $eventId not found in database")
                return@withContext Result.failure()
            }

            val event = dbEvent.toEvent()
            publishEligibleEvent(event, eventId, database)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.e(Citrine.TAG, "EventBroadcastWorker: Failed to broadcast event", e)
            Result.retry()
        }
    }

    private suspend fun publishEligibleEvent(event: Event, eventId: String, database: AppDatabase): Result {
        if (!isEligibleForExternalBroadcast(event)) {
            Log.d(Citrine.TAG, "EventBroadcastWorker: Skipping non-broadcastable event $eventId")
            return Result.success()
        }
        Log.d(Citrine.TAG, "EventBroadcastWorker: Broadcasting event $eventId to relays")
        val relays = getRelaysForEvent(event, database)
        if (relays.isNullOrEmpty()) {
            Log.d(Citrine.TAG, "EventBroadcastWorker: No relays found for event $eventId")
            return Result.success()
        }
        val client = applicationContext.citrine.relayClient.client
        if (!client.isActive()) {
            client.connect()
        }
        val result = client.publishAndConfirm(event, relayList = relays)
        client.disconnect()
        Log.d(Citrine.TAG, "EventBroadcastWorker: Success: $result broadcast event $eventId to relays")
        return if (result) Result.success() else Result.failure()
    }

    private suspend fun getRelaysForEvent(event: Event, database: AppDatabase): Set<NormalizedRelayUrl>? {
        val eventRelays = if (event.kind == AdvertisedRelayListEvent.KIND) {
            val advertisedRelayEvent = event as AdvertisedRelayListEvent
            advertisedRelayEvent.writeRelays()
        } else {
            null
        }

        val relaysFromEvent = eventRelays?.mapNotNull { urlString ->
            RelayUrlNormalizer.normalizeOrNull(urlString)?.let {
                NormalizedRelayUrl(url = it.url)
            }
        }

        if (!relaysFromEvent.isNullOrEmpty()) {
            return relaysFromEvent.toSet()
        }

        val advertisedRelayList = database.eventDao().getAdvertisedRelayList(event.pubKey)
        val outboxRelays = advertisedRelayList?.toEvent() as? AdvertisedRelayListEvent
        val writeRelays = outboxRelays?.writeRelays()?.mapNotNull { relay ->
            RelayUrlNormalizer.normalizeOrNull(relay)?.let {
                NormalizedRelayUrl(url = it.url)
            }
        }

        return writeRelays?.toSet()
    }
}
