package com.rideband.nav.transport

import android.content.Context
import com.rideband.nav.model.ConnectionStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.lang.reflect.Proxy

/**
 * Reflection-based bridge to Xiaomi Interconnect SDK (`com.xiaomi.xms.wearable.Wearable`)
 * compatible with both Notify for Xiaomi's `xms-wearable-lib` AAR and official Xiaomi XMS AAR
 * dropped into `android-app/app/libs/`.
 *
 * Compiles cleanly even when the proprietary AAR is not bundled.
 */
class InterconnectTransport(private val context: Context) : BandTransport {

    companion object {
        private const val WEARABLE_CLASS = "com.xiaomi.xms.wearable.Wearable"
        private const val ON_MSG_LISTENER_CLASS = "com.xiaomi.xms.wearable.message.OnMessageReceivedListener"
        private const val ON_SUCCESS_CLASS = "com.xiaomi.xms.wearable.tasks.OnSuccessListener"
        private const val ON_FAILURE_CLASS = "com.xiaomi.xms.wearable.tasks.OnFailureListener"
    }

    override val name: String = "Interconnect SDK"

    private val _status = MutableStateFlow(ConnectionStatus.DISCONNECTED)
    override val status: StateFlow<ConnectionStatus> = _status.asStateFlow()

    private val _statusMessage = MutableStateFlow("Not connected")
    override val statusMessage: StateFlow<String> = _statusMessage.asStateFlow()

    private val _incomingMessages = MutableSharedFlow<String>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    override val incomingMessages: SharedFlow<String> = _incomingMessages.asSharedFlow()

    private val _logs = MutableSharedFlow<String>(
        extraBufferCapacity = 128,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    override val logs: SharedFlow<String> = _logs.asSharedFlow()

    @Volatile private var activeNodeId: String? = null
    @Volatile private var messageApiInstance: Any? = null
    @Volatile private var registeredListener: Any? = null

    private fun log(msg: String) {
        _logs.tryEmit("[$name] $msg")
    }

    override suspend fun connect() = withContext(Dispatchers.IO) {
        disconnect()
        _status.value = ConnectionStatus.CONNECTING
        _statusMessage.value = "Probing com.xiaomi.xms.wearable.Wearable..."

        val wearableClass = try {
            Class.forName(WEARABLE_CLASS)
        } catch (_: ClassNotFoundException) {
            val msg = "Xiaomi XMS / xms-wearable-lib AAR not found in app/libs/. " +
                "Drop the AAR into android-app/app/libs/ or use Xiaomi Direct SPP/BLE or Simulator WS."
            _status.value = ConnectionStatus.ERROR
            _statusMessage.value = msg
            log(msg)
            return@withContext
        }

        try {
            val getNodeApi = wearableClass.getMethod("getNodeApi", Context::class.java)
            val getMessageApi = wearableClass.getMethod("getMessageApi", Context::class.java)

            val nodeApi = getNodeApi.invoke(null, context.applicationContext)
            val messageApi = getMessageApi.invoke(null, context.applicationContext)
            messageApiInstance = messageApi

            val nodesTask = nodeApi.javaClass.getMethod("getConnectedNodes").invoke(nodeApi)
            val nodesObj = awaitXmsTask(nodesTask)
            val nodesList = (nodesObj as? List<*>) ?: emptyList<Any>()
            val firstNode = nodesList.firstOrNull()
            if (firstNode == null) {
                _status.value = ConnectionStatus.ERROR
                _statusMessage.value = "No connected Band 11 node reported by Interconnect host app"
                log("getConnectedNodes returned empty list")
                return@withContext
            }

            val nodeId = extractStringFieldOrGetter(firstNode, "id", "getId")
                ?: firstNode.toString()
            val nodeName = extractStringFieldOrGetter(firstNode, "name", "getName")
                ?: "Xiaomi Band 11"

            registerMessageListener(messageApi, nodeId)
            activeNodeId = nodeId
            _status.value = ConnectionStatus.CONNECTED
            _statusMessage.value = "Connected via Interconnect to $nodeName ($nodeId)"
            log("Connected to XMS node=$nodeId ($nodeName)")
        } catch (e: Throwable) {
            val msg = "Interconnect SDK error: ${e.cause?.message ?: e.message}"
            _status.value = ConnectionStatus.ERROR
            _statusMessage.value = msg
            log(msg)
        }
    }

    override suspend fun disconnect() = withContext(Dispatchers.IO) {
        val api = messageApiInstance
        val nodeId = activeNodeId
        val listener = registeredListener
        if (api != null && nodeId != null && listener != null) {
            try {
                val listenerIf = Class.forName(ON_MSG_LISTENER_CLASS)
                val removeMethod = api.javaClass.getMethod(
                    "removeListener",
                    String::class.java,
                    listenerIf
                )
                removeMethod.invoke(api, nodeId, listener)
            } catch (_: Throwable) {
            }
        }
        activeNodeId = null
        messageApiInstance = null
        registeredListener = null
        _status.value = ConnectionStatus.DISCONNECTED
        _statusMessage.value = "Disconnected"
    }

    override suspend fun sendJson(json: String): Boolean = withContext(Dispatchers.IO) {
        val api = messageApiInstance ?: return@withContext false
        val nodeId = activeNodeId ?: return@withContext false
        if (_status.value != ConnectionStatus.CONNECTED) return@withContext false

        return@withContext try {
            val bytes = json.toByteArray(Charsets.UTF_8)
            val sendMethod = api.javaClass.getMethod(
                "sendMessage",
                String::class.java,
                ByteArray::class.java
            )
            val task = sendMethod.invoke(api, nodeId, bytes)
            awaitXmsTask(task)
            true
        } catch (e: Throwable) {
            log("Interconnect sendMessage failed: ${e.cause?.message ?: e.message}")
            false
        }
    }

    private fun registerMessageListener(messageApi: Any, nodeId: String) {
        val listenerIf = Class.forName(ON_MSG_LISTENER_CLASS)
        val proxy = Proxy.newProxyInstance(
            listenerIf.classLoader,
            arrayOf(listenerIf)
        ) { _, method, args ->
            if (method.name == "onMessageReceived" && args != null && args.size >= 2) {
                val raw = args[1] as? ByteArray
                if (raw != null) {
                    _incomingMessages.tryEmit(raw.toString(Charsets.UTF_8))
                }
            }
            null
        }
        val addMethod = messageApi.javaClass.getMethod(
            "addListener",
            String::class.java,
            listenerIf
        )
        addMethod.invoke(messageApi, nodeId, proxy)
        registeredListener = proxy
    }

    private suspend fun awaitXmsTask(task: Any?): Any? {
        if (task == null) return null
        val deferred = CompletableDeferred<Any?>()
        val successIf = Class.forName(ON_SUCCESS_CLASS)
        val failureIf = Class.forName(ON_FAILURE_CLASS)

        val successProxy = Proxy.newProxyInstance(
            successIf.classLoader,
            arrayOf(successIf)
        ) { _, method, args ->
            if (method.name == "onSuccess" && !deferred.isCompleted) {
                deferred.complete(args?.firstOrNull())
            }
            null
        }
        val failureProxy = Proxy.newProxyInstance(
            failureIf.classLoader,
            arrayOf(failureIf)
        ) { _, method, args ->
            if (method.name == "onFailure" && !deferred.isCompleted) {
                val ex = args?.firstOrNull() as? Throwable ?: RuntimeException("XMS task failed")
                deferred.completeExceptionally(ex)
            }
            null
        }

        task.javaClass.getMethod("addOnSuccessListener", successIf).invoke(task, successProxy)
        task.javaClass.getMethod("addOnFailureListener", failureIf).invoke(task, failureProxy)
        return withTimeoutOrNull(8_000L) { deferred.await() }
    }

    private fun extractStringFieldOrGetter(target: Any, fieldName: String, getterName: String): String? {
        return try {
            target.javaClass.getField(fieldName).get(target) as? String
        } catch (_: Throwable) {
            try {
                target.javaClass.getMethod(getterName).invoke(target) as? String
            } catch (_: Throwable) {
                null
            }
        }
    }
}
