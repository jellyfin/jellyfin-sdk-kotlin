package org.jellyfin.sdk.api.okhttp

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.onSuccess
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import okhttp3.OkHttp
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.jellyfin.sdk.api.client.util.AuthorizationHeaderBuilder
import org.jellyfin.sdk.api.sockets.SocketApiState
import org.jellyfin.sdk.api.sockets.SocketConnection

private val logger = KotlinLogging.logger {}

public class OkHttpSocketConnection(
	private val client: OkHttpClient,
	scope: CoroutineScope,
) : SocketConnection {
	private companion object {
		private const val CLOSE_REASON_NORMAL = 1000
		private const val INSTANCE_MESSAGE_BUFFER = 16
	}

	private val _currentInstance = MutableStateFlow<Instance?>(null)

	@OptIn(ExperimentalCoroutinesApi::class)
	public override val state: StateFlow<SocketApiState> = _currentInstance
		.flatMapLatest { it?.state ?: flowOf(SocketApiState.Disconnected()) }
		.stateIn(scope, SharingStarted.Eagerly, SocketApiState.Disconnected())

	@OptIn(ExperimentalCoroutinesApi::class)
	override val messages: Flow<String> = _currentInstance
		.flatMapLatest { it?.messages?.receiveAsFlow() ?: emptyFlow() }
		.buffer(Channel.RENDEZVOUS)

	init {
		scope.coroutineContext[Job]?.invokeOnCompletion { _currentInstance.getAndUpdate { null }?.close() }
	}

	override suspend fun connect(
		url: String,
		clientName: String,
		clientVersion: String,
		deviceId: String,
		deviceName: String,
		accessToken: String,
		languages: List<String>,
	): Boolean {
		disconnect()

		val request = Request.Builder().apply {
			url(url)
			val authorization = AuthorizationHeaderBuilder.buildHeader(
				clientName = clientName,
				clientVersion = clientVersion,
				deviceId = deviceId,
				deviceName = deviceName,
				accessToken = accessToken,
			)
			header("Authorization", authorization)
			header("User-Agent", "${clientName}/${clientVersion} via jellyfin-sdk-kotlin (OkHttp/${OkHttp.VERSION})")
			if (languages.isNotEmpty()) header("Accept-Language", languages.joinToString(","))
		}.build()

		logger.info { "Connecting to $url" }
		val instance = Instance(request)
		_currentInstance.value = instance

		// On success, wait for the public state to reflect Connected.
		// A disconnect ends the wait as soon as this instance reports it.
		combine(instance.state, state) { status, published ->
			when (status) {
				SocketApiState.Connecting -> false
				SocketApiState.Connected -> published == SocketApiState.Connected
				is SocketApiState.Disconnected -> true
			}
		}.first { it }

		return instance.state.value == SocketApiState.Connected && _currentInstance.value === instance
	}

	override suspend fun send(message: String): Boolean {
		logger.debug { "Sending (raw) message $message" }

		val ws = _currentInstance.value?.takeUnless { it.state.value is SocketApiState.Disconnected }?.connection

		// No existing socket
		if (ws == null) {
			logger.warn { "Unable to send message: webSocket is null" }
			return false
		}

		val sent = ws.send(message)
		if (!sent) logger.warn { "Unable to send message: OkHttp returned false" }

		return sent
	}

	override suspend fun disconnect() {
		val instance = _currentInstance.getAndUpdate { null } ?: return
		logger.info { "Disconnecting" }
		instance.close()
	}

	private inner class Instance(request: Request) : WebSocketListener() {
		val state = MutableStateFlow<SocketApiState>(SocketApiState.Connecting)
		val messages = Channel<String>(INSTANCE_MESSAGE_BUFFER)

		val connection = client.newWebSocket(request, this)

		override fun onOpen(webSocket: WebSocket, response: Response) {
			logger.debug { "WebSocket has opened" }
		}

		override fun onMessage(webSocket: WebSocket, text: String) {
			logger.debug { "Receiving (raw) message $text" }

			messages.trySendBlocking(text)
				.onSuccess { state.compareAndSet(SocketApiState.Connecting, SocketApiState.Connected) }
		}

		override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
			logger.debug { "WebSocket is closing, code=$code, reason=$reason" }
		}

		override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
			logger.debug { "WebSocket has closed, code=$code, reason=$reason" }
			state.value = SocketApiState.Disconnected()
			messages.close()
		}

		override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
			logger.warn(t) { "WebSocket has failed" }
			state.value = SocketApiState.Disconnected(t)
			messages.cancel()
		}

		fun close() {
			state.value = SocketApiState.Disconnected()
			messages.cancel()
			connection.close(CLOSE_REASON_NORMAL, null)
		}
	}
}
