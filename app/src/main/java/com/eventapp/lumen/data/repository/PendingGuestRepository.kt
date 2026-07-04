package com.eventapp.lumen.data.repository

import com.eventapp.lumen.data.model.Event
import com.eventapp.lumen.data.model.PendingGuest
import com.eventapp.lumen.util.Constants
import com.eventapp.lumen.util.Result
import com.google.firebase.Timestamp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.tasks.await
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class PendingGuestRepository @Inject constructor(
    private val firestore: FirebaseFirestore,
    private val auth: FirebaseAuth
) {
    private val currentUserId: String
        get() = auth.currentUser?.uid ?: throw IllegalStateException("User not authenticated")

    private fun pendingGuestDocumentId(eventId: String, userId: String): String {
        return "${eventId}_$userId"
    }
    
    suspend fun createPendingGuest(eventId: String, userId: String): Result<PendingGuest> {
        return try {
            if (userId != currentUserId) {
                throw IllegalStateException("User cannot create a join request for another account")
            }

            val pendingGuestId = pendingGuestDocumentId(eventId, userId)
            val eventRef = firestore.collection(Constants.COLLECTION_EVENTS).document(eventId)
            val userRef = firestore.collection(Constants.COLLECTION_USERS).document(userId)
            val pendingGuestRef = firestore.collection(Constants.COLLECTION_PENDING_GUESTS)
                .document(pendingGuestId)
            val userDoc = userRef.get().await()
            val pendingGuest = PendingGuest(
                pendingGuestId = pendingGuestId,
                eventId = eventId,
                userId = userId,
                userName = userDoc.getString("displayName") ?: "",
                userEmail = userDoc.getString("email") ?: "",
                userPhotoUrl = userDoc.getString("photoUrl") ?: "",
                requestedAt = Timestamp.now()
            )

            val batch = firestore.batch()
            batch.update(
                eventRef,
                mapOf(
                    "pendingGuestIds" to FieldValue.arrayUnion(userId),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            )
            batch.set(pendingGuestRef, pendingGuest)
            batch.commit().await()

            Result.Success(pendingGuest)
        } catch (e: Exception) {
            Result.Error(e.message ?: "Failed to create pending guest request")
        }
    }
    
    suspend fun getPendingGuest(eventId: String, userId: String): PendingGuest? {
        return try {
            val doc = firestore.collection(Constants.COLLECTION_PENDING_GUESTS)
                .document(pendingGuestDocumentId(eventId, userId))
                .get()
                .await()

            if (doc.exists()) {
                return doc.toObject(PendingGuest::class.java)
            }

            val result = firestore.collection(Constants.COLLECTION_PENDING_GUESTS)
                .whereEqualTo("eventId", eventId)
                .whereEqualTo("userId", userId)
                .limit(1)
                .get()
                .await()
            
            result.documents.firstOrNull()?.toObject(PendingGuest::class.java)
        } catch (e: Exception) {
            null
        }
    }
    
    fun observePendingGuests(eventId: String): Flow<List<PendingGuest>> = callbackFlow {
        val listener = firestore.collection(Constants.COLLECTION_PENDING_GUESTS)
            .whereEqualTo("eventId", eventId)
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    close(error)
                    return@addSnapshotListener
                }
                val pendingGuests = snapshot?.documents?.mapNotNull {
                    it.toObject(PendingGuest::class.java)
                } ?: emptyList()
                trySend(pendingGuests)
            }
        awaitClose { listener.remove() }
    }
    
    suspend fun deletePendingGuest(eventId: String, userId: String): Result<Unit> {
        return try {
            val result = firestore.collection(Constants.COLLECTION_PENDING_GUESTS)
                .whereEqualTo("eventId", eventId)
                .whereEqualTo("userId", userId)
                .get()
                .await()
            
            val batch = firestore.batch()
            result.documents.forEach { doc ->
                batch.delete(doc.reference)
            }
            batch.commit().await()
            
            Result.Success(Unit)
        } catch (e: Exception) {
            Result.Error(e.message ?: "Failed to delete pending guest")
        }
    }

    suspend fun rejectPendingGuest(eventId: String, userId: String): Result<Unit> {
        return try {
            val eventRef = firestore.collection(Constants.COLLECTION_EVENTS).document(eventId)
            val pendingGuestRef = firestore.collection(Constants.COLLECTION_PENDING_GUESTS)
                .document(pendingGuestDocumentId(eventId, userId))

            firestore.runTransaction { transaction ->
                val event = transaction.get(eventRef).toObject(Event::class.java)
                    ?: throw IllegalStateException("Event not found")
                val pendingGuestDoc = transaction.get(pendingGuestRef)

                if (event.hostId != currentUserId) {
                    throw IllegalStateException("Only the event host can reject guests")
                }

                if (!event.pendingGuestIds.contains(userId) && !pendingGuestDoc.exists()) {
                    throw IllegalStateException("Guest does not have a pending request")
                }

                transaction.update(
                    eventRef,
                    mapOf(
                        "pendingGuestIds" to FieldValue.arrayRemove(userId),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                )
                transaction.delete(pendingGuestRef)
            }.await()

            Result.Success(Unit)
        } catch (e: Exception) {
            Result.Error(e.message ?: "Failed to reject pending guest")
        }
    }
}
