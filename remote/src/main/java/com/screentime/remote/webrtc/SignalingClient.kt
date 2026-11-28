package com.screentime.remote.webrtc

import android.util.Log
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.DocumentChange
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import org.webrtc.IceCandidate
import org.webrtc.SessionDescription

/**
 * Handles WebRTC SDP Offer/Answer and ICE candidate exchange via Firestore.
 * Uses an epoch timestamp so the Host can stay in standby on the same permanent
 * 6-digit code and cleanly accept Viewer reconnects without stale ICE/SDP collisions.
 */
class SignalingClient {

    private val auth = FirebaseAuth.getInstance()
    private val db = FirebaseFirestore.getInstance()

    private var sessionListener: ListenerRegistration? = null
    private var candidatesListener: ListenerRegistration? = null

    private fun sessionDoc(code: String) = db.collection("remote_sessions").document(code)

    fun ensureAuth(onReady: () -> Unit, onError: (String) -> Unit) {
        if (auth.currentUser != null) {
            onReady()
            return
        }
        auth.signInAnonymously()
            .addOnSuccessListener { onReady() }
            .addOnFailureListener { e -> onError(e.message ?: "Firebase auth failed") }
    }

    /** Host: publish SDP offer with a fresh epoch and listen for viewer's answer + ICE candidates. */
    fun publishHostOffer(
        code: String,
        epoch: Long,
        offer: SessionDescription,
        screenWidth: Int,
        screenHeight: Int,
        onAnswerReceived: (SessionDescription) -> Unit,
        onIceCandidateReceived: (IceCandidate) -> Unit,
        onViewerLeft: () -> Unit,
        onSessionEnded: () -> Unit,
        onError: (String) -> Unit
    ) {
        cleanupListeners()

        val data = hashMapOf(
            "status" to "waiting",
            "epoch" to epoch,
            "createdAt" to System.currentTimeMillis(),
            "screenWidth" to screenWidth,
            "screenHeight" to screenHeight,
            "offer" to mapOf(
                "type" to offer.type.canonicalForm(),
                "sdp" to offer.description
            ),
            "answer" to null
        )

        sessionDoc(code).set(data)
            .addOnSuccessListener {
                var answerHandled = false
                var viewerLeftHandled = false

                sessionListener = sessionDoc(code).addSnapshotListener { snapshot, err ->
                    if (err != null || snapshot == null || !snapshot.exists()) return@addSnapshotListener
                    val docEpoch = snapshot.getLong("epoch") ?: 0L
                    if (docEpoch != epoch) return@addSnapshotListener

                    val status = snapshot.getString("status")
                    if (status == "ended") {
                        onSessionEnded()
                        return@addSnapshotListener
                    }
                    if (status == "viewer_left" && !viewerLeftHandled) {
                        viewerLeftHandled = true
                        onViewerLeft()
                        return@addSnapshotListener
                    }
                    if (!answerHandled) {
                        val answerMap = snapshot.get("answer") as? Map<*, *>
                        val sdp = answerMap?.get("sdp") as? String
                        if (!sdp.isNullOrEmpty()) {
                            answerHandled = true
                            onAnswerReceived(SessionDescription(SessionDescription.Type.ANSWER, sdp))
                        }
                    }
                }

                candidatesListener = sessionDoc(code).collection("viewer_candidates")
                    .whereEqualTo("epoch", epoch)
                    .addSnapshotListener { snapshots, err ->
                        if (err != null || snapshots == null) return@addSnapshotListener
                        for (change in snapshots.documentChanges) {
                            if (change.type == DocumentChange.Type.ADDED) {
                                parseIceCandidate(change.document.data)?.let(onIceCandidateReceived)
                            }
                        }
                    }
            }
            .addOnFailureListener { e ->
                onError(e.message ?: "Failed to create session")
            }
    }

    /** Viewer: fetch host's SDP offer & epoch, listen for matching ICE candidates & session end. */
    fun joinSession(
        code: String,
        onOfferReceived: (offer: SessionDescription, epoch: Long, hostWidth: Int, hostHeight: Int) -> Unit,
        onIceCandidateReceived: (IceCandidate) -> Unit,
        onSessionEnded: () -> Unit,
        onError: (String) -> Unit
    ) {
        cleanupListeners()

        sessionDoc(code).get()
            .addOnSuccessListener { doc ->
                if (!doc.exists()) {
                    onError("Session code $code not found. Make sure Child tapped 'Start Screen Share'.")
                    return@addOnSuccessListener
                }
                val status = doc.getString("status") ?: ""
                if (status == "ended") {
                    onError("Child stopped sharing. Ask them to tap 'Start Screen Share'.")
                    return@addOnSuccessListener
                }
                val epoch = doc.getLong("epoch") ?: 0L
                val offerMap = doc.get("offer") as? Map<*, *>
                val sdp = offerMap?.get("sdp") as? String
                if (sdp.isNullOrEmpty()) {
                    onError("Host is preparing... Please tap Connect again in 2 seconds.")
                    return@addOnSuccessListener
                }
                val w = (doc.getLong("screenWidth") ?: 1080L).toInt()
                val h = (doc.getLong("screenHeight") ?: 2400L).toInt()

                onOfferReceived(SessionDescription(SessionDescription.Type.OFFER, sdp), epoch, w, h)

                sessionListener = sessionDoc(code).addSnapshotListener { snapshot, _ ->
                    if (snapshot != null && snapshot.getString("status") == "ended") {
                        onSessionEnded()
                    }
                }

                candidatesListener = sessionDoc(code).collection("host_candidates")
                    .whereEqualTo("epoch", epoch)
                    .addSnapshotListener { snapshots, err ->
                        if (err != null || snapshots == null) return@addSnapshotListener
                        for (change in snapshots.documentChanges) {
                            if (change.type == DocumentChange.Type.ADDED) {
                                parseIceCandidate(change.document.data)?.let(onIceCandidateReceived)
                            }
                        }
                    }
            }
            .addOnFailureListener { e ->
                onError(e.message ?: "Failed to join session")
            }
    }

    fun sendViewerAnswer(code: String, epoch: Long, answer: SessionDescription) {
        val update = mapOf(
            "status" to "connected",
            "answer" to mapOf(
                "type" to answer.type.canonicalForm(),
                "sdp" to answer.description
            )
        )
        sessionDoc(code).update(update)
            .addOnFailureListener { e -> Log.e(TAG, "Failed to write answer: ${e.message}") }
    }

    fun sendIceCandidate(code: String, epoch: Long, isHost: Boolean, candidate: IceCandidate) {
        val sub = if (isHost) "host_candidates" else "viewer_candidates"
        val map = mapOf(
            "epoch" to epoch,
            "sdpMid" to candidate.sdpMid,
            "sdpMLineIndex" to candidate.sdpMLineIndex,
            "sdp" to candidate.sdp
        )
        sessionDoc(code).collection(sub).add(map)
            .addOnFailureListener { e -> Log.e(TAG, "Failed to add ICE candidate: ${e.message}") }
    }

    /** Viewer leaves without killing the Host's MediaProjection standby. */
    fun notifyViewerLeft(code: String?, epoch: Long) {
        cleanupListeners()
        if (!code.isNullOrBlank()) {
            sessionDoc(code).get().addOnSuccessListener { doc ->
                if (doc.exists() && doc.getLong("epoch") == epoch && doc.getString("status") != "ended") {
                    sessionDoc(code).update("status", "viewer_left")
                }
            }
        }
    }

    /** Host completely stops sharing. */
    fun endSession(code: String?) {
        cleanupListeners()
        if (!code.isNullOrBlank()) {
            sessionDoc(code).update("status", "ended")
                .addOnFailureListener { /* ignore */ }
        }
    }

    fun cleanupListeners() {
        sessionListener?.remove()
        sessionListener = null
        candidatesListener?.remove()
        candidatesListener = null
    }

    private fun parseIceCandidate(data: Map<String, Any>): IceCandidate? {
        val sdp = data["sdp"] as? String ?: return null
        val sdpMid = data["sdpMid"] as? String ?: ""
        val idx = (data["sdpMLineIndex"] as? Long)?.toInt() ?: 0
        return IceCandidate(sdpMid, idx, sdp)
    }

    companion object {
        private const val TAG = "SignalingClient"
    }
}
