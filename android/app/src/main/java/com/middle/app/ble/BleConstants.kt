package com.middle.app.ble

import java.util.UUID

val SERVICE_UUID: UUID = UUID.fromString("19b10000-e8f2-537e-4f6c-d104768a1214")
val CHARACTERISTIC_FILE_COUNT_UUID: UUID = UUID.fromString("19b10001-e8f2-537e-4f6c-d104768a1214")
val CHARACTERISTIC_FILE_INFO_UUID: UUID = UUID.fromString("19b10002-e8f2-537e-4f6c-d104768a1214")
val CHARACTERISTIC_AUDIO_DATA_UUID: UUID = UUID.fromString("19b10003-e8f2-537e-4f6c-d104768a1214")
val CHARACTERISTIC_COMMAND_UUID: UUID = UUID.fromString("19b10004-e8f2-537e-4f6c-d104768a1214")
val CHARACTERISTIC_VOLTAGE_UUID: UUID = UUID.fromString("19b10005-e8f2-537e-4f6c-d104768a1214")
val CHARACTERISTIC_PAIRING_UUID: UUID = UUID.fromString("19b10006-e8f2-537e-4f6c-d104768a1214")
val CHARACTERISTIC_CLICK_COUNT_UUID: UUID = UUID.fromString("19b10007-e8f2-537e-4f6c-d104768a1214")

const val COMMAND_REQUEST_NEXT: Byte = 0x01
const val COMMAND_ACK_RECEIVED: Byte = 0x02
const val COMMAND_SYNC_DONE: Byte = 0x03
const val COMMAND_START_STREAM: Byte = 0x04

const val REQUESTED_MTU = 517
const val MAX_FILE_TRANSFER_ATTEMPTS = 3
// An attempt fails when the pendant stays silent for this long, counted from
// START_STREAM and then from the last chunk. There is deliberately no limit on
// the total transfer time: a 45 s budget failed large files on all three
// attempts, and since the pendant always streams its oldest file first, that
// one file then blocked every later file.
//
// Why 10 s: the firmware retries a congested notification for 200 x 5 ms and
// then ends the stream without telling the phone, so a stall reaches Android as
// silence. The retry has to begin before the pendant's 30 s no-activity
// deadline ends the session; 10 s leaves room for the retry handshake, and
// REQUEST_NEXT is authenticated, so the handshake also renews that deadline.
const val TRANSFER_NO_DATA_TIMEOUT_MILLIS = 10_000L
const val GATT_OPERATION_TIMEOUT_MILLIS = 15_000L
// Android allows an app five scan starts in 30 seconds and silently refuses
// the rest, so no two starts may be closer than this. The rule leaves four
// starts for the ring library.
const val SCAN_MIN_START_INTERVAL_MILLIS = 30_000L
// Android 14+ downgrades a filtered scan to SCAN_MODE_LOW_POWER after ten
// minutes, so the pendant scan is restarted before that. Eight minutes also
// bounds a silently refused scan to eight minutes.
const val SCAN_MAX_AGE_MILLIS = 8 * 60 * 1000L
// How often the pendant loop re-runs the "start a scan now?" rule. Short
// enough that a Bluetooth toggle is noticed promptly, long enough to cost
// nothing next to the scan it watches.
const val SCAN_LOOP_POLL_MILLIS = 500L
