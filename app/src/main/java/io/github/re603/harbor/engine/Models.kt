package io.github.re603.harbor.engine

enum class TState { WAITING, ACTIVE, DONE, FAILED, CANCELLED }

/** One sending or receiving job, as the UI shows it. */
data class Transfer(
    val id: String,
    val deviceId: String,
    val deviceName: String,
    val outgoing: Boolean,
    /** Name of the first top-level item. */
    val name: String,
    /** Number of top-level items (a folder counts as one). */
    val tops: Int,
    val files: Int,
    /** Total size in bytes, or -1 when not known. */
    val bytes: Long,
    val done: Long,
    val state: TState,
    val time: Long,
    /** Content Uri of the received file, when there is exactly one to open. */
    val open: String? = null,
    val mime: String? = null,
) {
    val finished get() = state != TState.WAITING && state != TState.ACTIVE
}

/** [kind] is "pc", "phone" or "tablet". */
data class DeviceUi(val id: String, val name: String, val online: Boolean, val kind: String = "pc")

/** An unpaired device that can be added right now. */
data class NearbyUi(val id: String, val name: String, val kind: String)

/**
 * ASK: the other device asked; waiting for Accept or Decline here.
 * WAITING: this device asked; waiting for the other one to accept.
 * WORKING: accepted, finishing.
 */
enum class PairStep { ASK, WAITING, WORKING, DONE, DECLINED, FAILED }

/** The device being paired; [kind] is "pc", "phone" or "tablet". */
data class PairingUi(val pcId: String, val pcName: String, val step: PairStep, val kind: String = "pc")

/** The target that means "every paired device". */
const val ALL_DEVICES = "all"

data class UiState(
    val meName: String = "",
    val devices: List<DeviceUi> = emptyList(),
    val targetId: String? = null,
    val pairing: PairingUi? = null,
    val transfers: List<Transfer> = emptyList(),
    /** Unpaired devices found while the "Add device" screen is open. */
    val nearby: List<NearbyUi> = emptyList(),
    /** This device is on no local network: no Wi-Fi, and it is not a hotspot itself. */
    val noNetwork: Boolean = false,
    val loaded: Boolean = false,
) {
    val target: DeviceUi?
        get() = devices.firstOrNull { it.id == targetId } ?: devices.firstOrNull()

    /** "All devices" is chosen (it only exists with two or more). */
    val all: Boolean
        get() = targetId == ALL_DEVICES && devices.size > 1

    /** The devices a send goes to. */
    val targets: List<DeviceUi>
        get() = if (all) devices else listOfNotNull(target)
}
