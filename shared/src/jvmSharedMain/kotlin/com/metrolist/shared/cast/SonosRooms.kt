package com.metrolist.shared.cast

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.w3c.dom.Document

/** A visible room in a Sonos household, with the player id of the group coordinator it currently plays with. */
internal data class SonosRoom(
    val id: String,
    val name: String,
    val location: String,
    val coordinatorId: String,
)

/** Lists every visible room once. Bonded surrounds, subs and the second speaker of a stereo pair are invisible. */
internal fun List<SonosGroup>.rooms(): List<SonosRoom> =
    flatMap { group ->
        group.members.filter { it.visible && isLanRendererLocation(it.location) }.map { member ->
            val id = member.id.removePrefix("uuid:")
            SonosRoom(id, member.name.ifEmpty { id }, member.location, group.coordinator.id.removePrefix("uuid:"))
        }
    }.distinctBy { it.id }

internal suspend fun fetchSonosRooms(speakerLocation: String): List<SonosRoom> =
    withContext(Dispatchers.IO) { requestSonosGroups(speakerLocation).rooms() }

/** Makes the room play in sync with the group led by [coordinatorId], leaving any group it was in. */
internal suspend fun joinSonosGroup(
    room: SonosRoom,
    coordinatorId: String,
) = withContext(Dispatchers.IO) {
    val _ =
        sonosSoap(
            sonosControlUrl(room.location, SONOS_AV_TRANSPORT_CONTROL_PATH),
            SONOS_AV_TRANSPORT_SERVICE,
            "SetAVTransportURI",
            "<InstanceID>0</InstanceID><CurrentURI>x-rincon:${xmlEscape(coordinatorId)}</CurrentURI>" +
                "<CurrentURIMetaData></CurrentURIMetaData>",
        )
}

/** Makes [newCoordinatorId], a room in the same group, lead it and carry on playback while [leader] leaves the group. */
internal suspend fun delegateSonosGroup(
    leader: SonosRoom,
    newCoordinatorId: String,
) = withContext(Dispatchers.IO) {
    val _ =
        sonosSoap(
            sonosControlUrl(leader.location, SONOS_AV_TRANSPORT_CONTROL_PATH),
            SONOS_AV_TRANSPORT_SERVICE,
            "DelegateGroupCoordinationTo",
            "<InstanceID>0</InstanceID><NewCoordinator>${xmlEscape(newCoordinatorId)}</NewCoordinator><RejoinGroup>0</RejoinGroup>",
        )
}

/** Takes the room out of its group; it stops playing and becomes a group of its own. */
internal suspend fun leaveSonosGroup(room: SonosRoom) =
    withContext(Dispatchers.IO) {
        val _ =
            sonosSoap(
                sonosControlUrl(room.location, SONOS_AV_TRANSPORT_CONTROL_PATH),
                SONOS_AV_TRANSPORT_SERVICE,
                "BecomeCoordinatorOfStandaloneGroup",
                "<InstanceID>0</InstanceID>",
            )
    }

internal suspend fun readSonosRoomVolume(room: SonosRoom): Float? =
    withContext(Dispatchers.IO) {
        runCatching {
            sonosSoap(
                sonosControlUrl(room.location, SONOS_RENDERING_CONTROL_PATH),
                SONOS_RENDERING_CONTROL_SERVICE,
                "GetVolume",
                "<InstanceID>0</InstanceID><Channel>Master</Channel>",
            ).text("CurrentVolume")?.toFloatOrNull()?.div(100f)?.coerceIn(0f, 1f)
        }.getOrNull()
    }

internal suspend fun setSonosRoomVolume(
    room: SonosRoom,
    volume: Float,
) = withContext(Dispatchers.IO) {
    val _ =
        sonosSoap(
            sonosControlUrl(room.location, SONOS_RENDERING_CONTROL_PATH),
            SONOS_RENDERING_CONTROL_SERVICE,
            "SetVolume",
            "<InstanceID>0</InstanceID><Channel>Master</Channel><DesiredVolume>${dlnaVolumePercent(volume)}</DesiredVolume>",
        )
}

/** The Sonos player id (RINCON_…) behind a discovered Sonos device, whose id carries its UPnP UDN. */
internal fun sonosPlayerId(device: CastDevice): String? =
    device
        .takeIf { it.protocol == CastProtocol.SONOS }
        ?.id
        ?.removePrefix("dlna:")
        ?.removePrefix("uuid:")
        ?.takeIf(String::isNotEmpty)

private fun sonosSoap(
    url: String,
    serviceType: String,
    action: String,
    arguments: String,
): Document {
    val envelope =
        """<?xml version="1.0" encoding="utf-8"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" """ +
            """s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:$action xmlns:u="$serviceType">$arguments""" +
            """</u:$action></s:Body></s:Envelope>"""
    val response =
        localHttpRequest(
            uri = validatedLocalHttpUri(url),
            method = "POST",
            headers =
                mapOf(
                    "Content-Type" to "text/xml; charset=utf-8",
                    "SOAPACTION" to "\"$serviceType#$action\"",
                ),
            body = envelope.toByteArray(Charsets.UTF_8),
        )
    if (response.status == 403) throw SonosUpnpDisabledException()
    check(response.status in 200..299) { "SOAP $action failed with HTTP ${response.status}${upnpErrorSummary(response.body)}" }
    return parseXml(response.body)
}

private fun sonosControlUrl(
    speakerLocation: String,
    path: String,
): String = validatedLocalHttpUri(speakerLocation).resolve(path).toString()

private const val SONOS_AV_TRANSPORT_CONTROL_PATH = "/MediaRenderer/AVTransport/Control"
private const val SONOS_AV_TRANSPORT_SERVICE = "urn:schemas-upnp-org:service:AVTransport:1"
private const val SONOS_RENDERING_CONTROL_PATH = "/MediaRenderer/RenderingControl/Control"
private const val SONOS_RENDERING_CONTROL_SERVICE = "urn:schemas-upnp-org:service:RenderingControl:1"
