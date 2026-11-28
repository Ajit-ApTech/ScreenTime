package com.screentime.remote.webrtc

import org.webrtc.PeerConnection

object WebRtcConfig {
    /**
     * Free Google STUN servers for P2P NAT traversal (works on most Wi-Fi networks).
     * For strict 4G/5G carrier CGNAT, add a TURN server entry here (e.g. Metered.ca or coturn).
     */
    fun getIceServers(): List<PeerConnection.IceServer> {
        return listOf(
            PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun2.l.google.com:19302").createIceServer()
        )
    }
}
