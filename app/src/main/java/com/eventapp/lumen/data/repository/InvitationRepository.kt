package com.eventapp.lumen.data.repository

import com.eventapp.lumen.data.model.Event
import com.eventapp.lumen.data.model.Invitation
import com.eventapp.lumen.data.model.InvitationStatus
import com.eventapp.lumen.util.Constants
import com.eventapp.lumen.util.InviteCodeGenerator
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
class InvitationRepository @Inject constructor(
    private val firestore: FirebaseFirestore,
    private val auth: FirebaseAuth
) {
    private val currentUserId: String
        get() = auth.currentUser?.uid ?: throw IllegalStateException("User not authenticated")

    private fun invitationDocumentId(eventId: String, userId: String): String {
        return "${eventId}_$userId"
    }
    
    suspend fun approvePendingGuest(eventId: String, userId: String): Result<Invitation> {
        return try {
            val invitationId = invitationDocumentId(eventId, userId)
            val eventRef = firestore.collection(Constants.COLLECTION_EVENTS).document(eventId)
            val userRef = firestore.collection(Constants.COLLECTION_USERS).document(userId)
            val invitationRef = firestore.collection(Constants.COLLECTION_INVITATIONS)
                .document(invitationId)
            val pendingGuestRef = firestore.collection(Constants.COLLECTION_PENDING_GUESTS)
                .document("${eventId}_$userId")
            val qrToken = InviteCodeGenerator.generateQRToken()

            val invitation = firestore.runTransaction { transaction ->
                val event = transaction.get(eventRef).toObject(Event::class.java)
                    ?: throw IllegalStateException("Event not found")
                val userDoc = transaction.get(userRef)
                val invitationDoc = transaction.get(invitationRef)
                val pendingGuestDoc = transaction.get(pendingGuestRef)

                if (event.hostId != currentUserId) {
                    throw IllegalStateException("Only the event host can approve guests")
                }

                if (invitationDoc.exists()) {
                    val existingInvitation = invitationDoc.toObject(Invitation::class.java)
                        ?: throw IllegalStateException("Invitation could not be read")
                    transaction.update(
                        eventRef,
                        mapOf(
                            "pendingGuestIds" to FieldValue.arrayRemove(userId),
                            "guestIds" to FieldValue.arrayUnion(userId),
                            "updatedAt" to FieldValue.serverTimestamp()
                        )
                    )
                    transaction.delete(pendingGuestRef)
                    return@runTransaction existingInvitation
                }

                if (!event.pendingGuestIds.contains(userId) && !pendingGuestDoc.exists()) {
                    throw IllegalStateException("Guest does not have a pending request")
                }

                if (event.maxGuests != null && event.guestIds.size >= event.maxGuests) {
                    throw IllegalStateException("Event is full")
                }

                val invitation = Invitation(
                    invitationId = invitationId,
                    eventId = eventId,
                    userId = userId,
                    userName = userDoc.getString("displayName") ?: "",
                    userEmail = userDoc.getString("email") ?: "",
                    userPhotoUrl = userDoc.getString("photoUrl") ?: "",
                    status = InvitationStatus.PENDING,
                    qrToken = qrToken,
                    checkedIn = false,
                    checkedInAt = null,
                    createdAt = Timestamp.now()
                )

                transaction.update(
                    eventRef,
                    mapOf(
                        "pendingGuestIds" to FieldValue.arrayRemove(userId),
                        "guestIds" to FieldValue.arrayUnion(userId),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                )
                transaction.set(invitationRef, invitation)
                transaction.delete(pendingGuestRef)
                invitation
            }.await()

            Result.Success(invitation)
        } catch (e: Exception) {
            Result.Error(e.message ?: "Failed to approve pending guest")
        }
    }
    
    suspend fun updateInvitationStatus(
        invitationId: String,
        status: InvitationStatus
    ): Result<Unit> {
        return try {
            firestore.collection(Constants.COLLECTION_INVITATIONS)
                .document(invitationId)
                .update("status", status.name)
                .await()
            Result.Success(Unit)
        } catch (e: Exception) {
            Result.Error(e.message ?: "Failed to update invitation")
        }
    }
    
    suspend fun acceptInvitation(invitationId: String): Result<Unit> {
        return updateInvitationStatus(invitationId, InvitationStatus.ACCEPTED)
    }
    
    suspend fun declineInvitation(invitationId: String): Result<Unit> {
        return updateInvitationStatus(invitationId, InvitationStatus.DECLINED)
    }
    
    suspend fun getInvitation(invitationId: String): Invitation? {
        return try {
            firestore.collection(Constants.COLLECTION_INVITATIONS)
                .document(invitationId)
                .get()
                .await()
                .toObject(Invitation::class.java)
        } catch (e: Exception) {
            null
        }
    }
    
    suspend fun getInvitationForUserAndEvent(userId: String, eventId: String): Invitation? {
        return try {
            val doc = firestore.collection(Constants.COLLECTION_INVITATIONS)
                .document(invitationDocumentId(eventId, userId))
                .get()
                .await()

            if (doc.exists()) {
                return doc.toObject(Invitation::class.java)
            }

            val result = firestore.collection(Constants.COLLECTION_INVITATIONS)
                .whereEqualTo("userId", userId)
                .whereEqualTo("eventId", eventId)
                .limit(1)
                .get()
                .await()
            
            result.documents.firstOrNull()?.toObject(Invitation::class.java)
        } catch (e: Exception) {
            null
        }
    }
    
    fun observeEventInvitations(eventId: String): Flow<List<Invitation>> = callbackFlow {
        val listener = firestore.collection(Constants.COLLECTION_INVITATIONS)
            .whereEqualTo("eventId", eventId)
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    close(error)
                    return@addSnapshotListener
                }
                val invitations = snapshot?.documents?.mapNotNull {
                    it.toObject(Invitation::class.java)
                } ?: emptyList()
                trySend(invitations)
            }
        awaitClose { listener.remove() }
    }
    
    suspend fun checkInGuest(qrToken: String, eventId: String): Result<Invitation> {
        return try {
            // Find invitation by QR token
            val result = firestore.collection(Constants.COLLECTION_INVITATIONS)
                .whereEqualTo("qrToken", qrToken)
                .whereEqualTo("eventId", eventId)
                .limit(1)
                .get()
                .await()
            
            val invitation = result.documents.firstOrNull()?.toObject(Invitation::class.java)
                ?: return Result.Error("Invitation not found")
            
            if (invitation.checkedIn) {
                return Result.Error("Guest already checked in")
            }
            
            // Update check-in status
            firestore.collection(Constants.COLLECTION_INVITATIONS)
                .document(invitation.invitationId)
                .update(
                    mapOf(
                        "checkedIn" to true,
                        "checkedInAt" to FieldValue.serverTimestamp()
                    )
                )
                .await()
            
            Result.Success(invitation.copy(checkedIn = true, checkedInAt = Timestamp.now()))
        } catch (e: Exception) {
            Result.Error(e.message ?: "Failed to check in guest")
        }
    }
    
    suspend fun getMyInvitationForEvent(eventId: String): Invitation? {
        return getInvitationForUserAndEvent(currentUserId, eventId)
    }
}
