// Written from the protocol description in this repository and own captures; contains no third-party implementation code.
//
// mDNS / DNS-SD announcement behind an interface, so the library and its tests do
// not depend on Android. Shared by both protocols (`_wahoo-fitness-tnp._tcp`,
// `_openbikecontrol._tcp`). The host owns mDNS; the library only adds and removes
// its services. The Android implementation (NsdManager) is in kotlin/android/.
package io.homewind.ridecontrol.core

/** What is announced. txt keys and values are strings (NETWORK.md section 2). */
data class Announcement(
    val instance: String,
    val hostname: String,
    val port: Int,
    val serviceType: String,
    val txt: Map<String, String>,
)

enum class AnnouncementState { STOPPED, REGISTERING, REGISTERED, FAILED }

/** Reports the state of the announcement; detail is e.g. an error code or the registered name. May be called on any thread. */
fun interface AnnouncerListener {
    fun onAnnouncementState(state: AnnouncementState, detail: String?)
}

interface Announcer {
    /**
     * Starts (or replaces) the announcement. Called from the owning target's or transport's thread.
     * May throw; the transport catches, logs and reports FAILED.
     */
    fun start(announcement: Announcement)

    /** Withdraws the announcement. May be asynchronous; may throw (caught by the transport). */
    fun stop()

    /** Set by the transport before start(). Implementations report their state through it. */
    fun setListener(listener: AnnouncerListener?) {}
}

/** Announces nothing (tests, or when the app announces by itself). Reports REGISTERED at once. */
class NoopAnnouncer : Announcer {
    @Volatile var current: Announcement? = null
        private set
    @Volatile private var listener: AnnouncerListener? = null
    override fun setListener(listener: AnnouncerListener?) { this.listener = listener }
    override fun start(announcement: Announcement) {
        current = announcement
        listener?.onAnnouncementState(AnnouncementState.REGISTERED, announcement.instance)
    }
    override fun stop() {
        current = null
        listener?.onAnnouncementState(AnnouncementState.STOPPED, null)
    }
}

