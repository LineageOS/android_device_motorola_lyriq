/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.motorola.simswitch

import android.content.Context
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.RemoteException
import android.os.ServiceManager
import android.telephony.TelephonyManager
import android.util.Log
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class MtkSimSwitchService(private val context: Context) {

    private data class RawResponse(val error: Int, val data: ByteArray?)

    private val lock = Any()
    private var modemBinder: IBinder? = null
    private val nextSerial = AtomicInteger(1)
    private val pendingRequests = ConcurrentHashMap<Int, CompletableFuture<RawResponse>>()

    private val deathRecipient =
        IBinder.DeathRecipient {
            Log.w(TAG, "IMtkRadioExModem died")
            synchronized(lock) { modemBinder = null }
            failAllPending()
        }

    private val responseStub =
        object : Binder() {
            init {
                markVintfStability()
                attachInterface(null, RESPONSE_DESCRIPTOR)
            }

            override fun onTransact(
                code: Int,
                data: Parcel,
                reply: Parcel?,
                flags: Int,
            ): Boolean {
                when (code) {
                    INTERFACE_TRANSACTION -> {
                        reply?.writeString(RESPONSE_DESCRIPTOR)
                        return true
                    }
                    TRANSACTION_GET_INTERFACE_VERSION -> {
                        data.enforceInterface(RESPONSE_DESCRIPTOR)
                        reply?.writeNoException()
                        reply?.writeInt(INTERFACE_VERSION)
                        return true
                    }
                    TRANSACTION_GET_INTERFACE_HASH -> {
                        data.enforceInterface(RESPONSE_DESCRIPTOR)
                        reply?.writeNoException()
                        reply?.writeString(INTERFACE_HASH)
                        return true
                    }
                    TRANSACTION_SEND_REQUEST_RAW_RESPONSE -> {
                        data.enforceInterface(RESPONSE_DESCRIPTOR)
                        val (type, serial, error) = readRadioResponseInfo(data)
                        val responseBytes = data.createByteArray()
                        if (type == RESPONSE_SOLICITED_ACK_EXP) {
                            sendResponseAcknowledgement()
                        }
                        pendingRequests
                            .remove(serial)
                            ?.complete(RawResponse(error, responseBytes))
                        return true
                    }
                    TRANSACTION_RESTART_RILD_RESPONSE -> {
                        data.enforceInterface(RESPONSE_DESCRIPTOR)
                        val (type, serial, error) = readRadioResponseInfo(data)
                        if (type == RESPONSE_SOLICITED_ACK_EXP) {
                            sendResponseAcknowledgement()
                        }
                        pendingRequests.remove(serial)?.complete(RawResponse(error, null))
                        return true
                    }
                    else -> {
                        return super.onTransact(code, data, reply, flags)
                    }
                }
            }
        }

    private val indicationStub =
        object : Binder() {
            init {
                markVintfStability()
                attachInterface(null, INDICATION_DESCRIPTOR)
            }

            override fun onTransact(
                code: Int,
                data: Parcel,
                reply: Parcel?,
                flags: Int,
            ): Boolean {
                when (code) {
                    INTERFACE_TRANSACTION -> {
                        reply?.writeString(INDICATION_DESCRIPTOR)
                        return true
                    }
                    TRANSACTION_GET_INTERFACE_VERSION -> {
                        data.enforceInterface(INDICATION_DESCRIPTOR)
                        reply?.writeNoException()
                        reply?.writeInt(INTERFACE_VERSION)
                        return true
                    }
                    TRANSACTION_GET_INTERFACE_HASH -> {
                        data.enforceInterface(INDICATION_DESCRIPTOR)
                        reply?.writeNoException()
                        reply?.writeString(INTERFACE_HASH)
                        return true
                    }
                    else -> return true
                }
            }
        }

    private fun readRadioResponseInfo(data: Parcel): Triple<Int, Int, Int> {
        if (data.readInt() == 0) {
            return Triple(0, -1, -1)
        }
        val startPos = data.dataPosition()
        val parcelSize = data.readInt()
        if (parcelSize < 4) {
            return Triple(0, -1, -1)
        }
        val type = data.readInt()
        val serial = data.readInt()
        val error = data.readInt()
        data.setDataPosition(startPos + parcelSize)
        return Triple(type, serial, error)
    }

    private fun getModemBinder(): IBinder? {
        synchronized(lock) {
            modemBinder?.let {
                if (it.isBinderAlive) return it
                modemBinder = null
            }

            val binder = ServiceManager.checkService(MODEM_SERVICE_NAME)
            if (binder == null) {
                Log.w(TAG, "Service $MODEM_SERVICE_NAME not available")
                return null
            }

            try {
                binder.linkToDeath(deathRecipient, 0)
                setResponseFunctionsMtk(binder)
                modemBinder = binder
                return binder
            } catch (e: RemoteException) {
                Log.e(TAG, "Failed to initialize $MODEM_SERVICE_NAME", e)
                return null
            }
        }
    }

    private fun setResponseFunctionsMtk(binder: IBinder) {
        val data = Parcel.obtain(binder)
        try {
            data.writeInterfaceToken(MODEM_DESCRIPTOR)
            data.writeStrongBinder(responseStub)
            data.writeStrongBinder(indicationStub)
            if (!binder.transact(TRANSACTION_SET_RESPONSE_FUNCTIONS_MTK, data, null, IBinder.FLAG_ONEWAY)) {
                throw RemoteException("setResponseFunctionsMtk failed")
            }
        } finally {
            data.recycle()
        }
    }

    private fun sendResponseAcknowledgement() {
        val binder = synchronized(lock) { modemBinder } ?: return
        val data = Parcel.obtain(binder)
        try {
            data.writeInterfaceToken(MODEM_DESCRIPTOR)
            binder.transact(TRANSACTION_RESPONSE_ACKNOWLEDGEMENT_MTK, data, null, IBinder.FLAG_ONEWAY)
        } catch (e: RemoteException) {
            Log.w(TAG, "responseAcknowledgementMtk failed", e)
        } finally {
            data.recycle()
        }
    }

    private fun executeAtCommand(cmd: String): String? {
        val binder = getModemBinder() ?: return null
        val serial = nextSerial.incrementAndGet()
        val future = CompletableFuture<RawResponse>()
        pendingRequests[serial] = future

        val reqBytes = cmd.toByteArray(Charsets.UTF_8) + 0.toByte()
        val data = Parcel.obtain(binder)
        try {
            data.writeInterfaceToken(MODEM_DESCRIPTOR)
            data.writeInt(serial)
            data.writeByteArray(reqBytes)
            data.writeInt(CLIENT_ID)
            if (!binder.transact(TRANSACTION_SEND_REQUEST_RAW, data, null, IBinder.FLAG_ONEWAY)) {
                pendingRequests.remove(serial)
                Log.e(TAG, "sendRequestRaw transact returned false")
                return null
            }
        } catch (e: RemoteException) {
            pendingRequests.remove(serial)
            Log.e(TAG, "sendRequestRaw failed", e)
            return null
        } finally {
            data.recycle()
        }

        val response =
            try {
                future.get(AT_CMD_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (e: Exception) {
                pendingRequests.remove(serial)
                Log.e(TAG, "AT command '$cmd' timed out or failed", e)
                return null
            }

        if (response.error != 0) {
            Log.e(TAG, "AT command '$cmd' returned RIL error ${response.error}")
            return null
        }

        val bytes = response.data ?: return ""
        val end = bytes.indexOf(0.toByte()).let { if (it >= 0) it else bytes.size }
        return String(bytes, 0, end, Charsets.UTF_8)
    }

    private fun restartRild() {
        val binder = getModemBinder() ?: return
        val serial = nextSerial.incrementAndGet()
        val data = Parcel.obtain(binder)
        try {
            data.writeInterfaceToken(MODEM_DESCRIPTOR)
            data.writeInt(serial)
            data.writeInt(CLIENT_ID)
            binder.transact(TRANSACTION_RESTART_RILD, data, null, IBinder.FLAG_ONEWAY)
        } catch (e: RemoteException) {
            Log.e(TAG, "restartRILD failed", e)
        } finally {
            data.recycle()
        }
    }

    private fun failAllPending() {
        val keys = pendingRequests.keys.toList()
        for (key in keys) {
            pendingRequests.remove(key)?.complete(RawResponse(-1, null))
        }
    }

    fun getActiveSimSlot(): Int {
        val response = executeAtCommand(AT_GET_SLOT_SWITCH) ?: return -1
        if (!response.contains("OK")) {
            Log.e(TAG, "getActiveSimSlot unexpected response: $response")
            return -1
        }

        for (line in response.split("\r\n")) {
            val idx = line.indexOf(ESBP_PREFIX)
            if (idx >= 0) {
                val slotStr = line.substring(idx + ESBP_PREFIX.length).trim()
                return slotStr.toIntOrNull() ?: -1
            }
        }
        Log.e(TAG, "getActiveSimSlot failed to parse response: $response")
        return -1
    }

    fun setActiveSimSlot(slot: Int): Boolean {
        val response = executeAtCommand("$AT_SET_SLOT_SWITCH_PREFIX$slot") ?: return false
        if (!response.contains("OK")) {
            Log.e(TAG, "setActiveSimSlot error response: $response")
            return false
        }

        val telephonyManager = context.getSystemService(TelephonyManager::class.java)
        telephonyManager?.setSimPowerState(
            TelephonyManager.CARD_POWER_DOWN,
            { obj: Runnable? -> obj?.run() },
            { i: Int? -> Log.d(TAG, "sim power down result: $i") },
        )

        restartRild()
        return true
    }

    fun release() {
        synchronized(lock) {
            modemBinder?.unlinkToDeath(deathRecipient, 0)
            modemBinder = null
        }
        failAllPending()
    }

    companion object {
        private const val TAG = "MotoSimSwitch: MtkSimSwitchService"

        private const val MODEM_DESCRIPTOR =
            "vendor.mediatek.hardware.mtkradioex.modem.IMtkRadioExModem"
        private const val RESPONSE_DESCRIPTOR =
            "vendor.mediatek.hardware.mtkradioex.modem.IMtkRadioExModemResponse"
        private const val INDICATION_DESCRIPTOR =
            "vendor.mediatek.hardware.mtkradioex.modem.IMtkRadioExModemIndication"
        private const val MODEM_SERVICE_NAME = "$MODEM_DESCRIPTOR/slot1"

        private const val INTERFACE_VERSION = 2
        private const val INTERFACE_HASH = "87512b9a1978fdb596a8d9176854d3761382dc82"
        private const val CLIENT_ID = 0

        private const val TRANSACTION_RESTART_RILD = 5
        private const val TRANSACTION_SEND_REQUEST_RAW = 10
        private const val TRANSACTION_RESPONSE_ACKNOWLEDGEMENT_MTK = 25
        private const val TRANSACTION_SET_RESPONSE_FUNCTIONS_MTK = 26

        private const val TRANSACTION_RESTART_RILD_RESPONSE = 3
        private const val TRANSACTION_SEND_REQUEST_RAW_RESPONSE = 6

        private const val TRANSACTION_GET_INTERFACE_HASH = 16777214
        private const val TRANSACTION_GET_INTERFACE_VERSION = 16777215

        private const val RESPONSE_SOLICITED_ACK_EXP = 1

        private const val AT_GET_SLOT_SWITCH = "AT+ESBP=7,\"MOT_SLOT_SWITCH\""
        private const val AT_SET_SLOT_SWITCH_PREFIX = "AT+ESBP=5,\"MOT_SLOT_SWITCH\","
        private const val ESBP_PREFIX = "ESBP: "

        private const val AT_CMD_TIMEOUT_MS = 3000L
    }
}
