package com.gggateway.gateway;

import io.ktor.http.cio.Request;
import io.ktor.network.sockets.Socket;
import io.ktor.server.application.Application;
import io.ktor.server.cio.CIOApplicationCall;
import io.ktor.server.cio.backend.ServerIncomingConnection;
import io.ktor.server.cio.backend.ServerRequestScope;
import io.ktor.server.cio.backend.SocketAddressUtilsJvmKt;
import io.ktor.server.engine.BaseApplicationCall;
import io.ktor.utils.io.ByteReadChannel;
import io.ktor.utils.io.ByteWriteChannel;
import kotlin.coroutines.CoroutineContext;

// JVM bridge to the call and socket types in the pinned Ktor CIO engine.
final class CioRequestBridge {
    private CioRequestBridge() {}

    static ServerIncomingConnection connection(Socket socket, ByteReadChannel input, ByteWriteChannel output) {
        return new ServerIncomingConnection(input, output,
                SocketAddressUtilsJvmKt.toNetworkAddress(socket.getRemoteAddress()),
                SocketAddressUtilsJvmKt.toNetworkAddress(socket.getLocalAddress()));
    }

    static BaseApplicationCall call(Application app, Request request, ServerRequestScope scope,
                                    CoroutineContext dispatcher, CoroutineContext context) {
        return new CIOApplicationCall(app, request, scope.getInput(), scope.getOutput(), dispatcher, dispatcher,
                scope.getUpgraded(), scope.getRemoteAddress(), scope.getLocalAddress(), context);
    }

    static void release(BaseApplicationCall call) {
        ((CIOApplicationCall) call).release$ktor_server_cio();
    }
}
