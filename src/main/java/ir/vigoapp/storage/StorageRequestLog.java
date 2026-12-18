package ir.vigoapp.storage;

import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.ForwardingServerCall;
import io.grpc.ForwardingServerCallListener;
import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.event.Level;
import org.springframework.core.NestedExceptionUtils;

/** One summary per RPC, including streams that end before the handler sends a response. */
final class StorageRequestLog implements ServerInterceptor {
    private static final Logger log = LoggerFactory.getLogger(StorageRequestLog.class);
    private static final Context.Key<CallLog> CURRENT = Context.key("storage-request-log");
    private final String caller;
    private final boolean plaintext;
    private final String backend;

    StorageRequestLog(String identity, boolean plaintext, String backend) {
        this.caller = plaintext ? "unverified" : identity.substring(identity.lastIndexOf('/') + 1);
        this.plaintext = plaintext;
        this.backend = backend;
    }

    // Only pass server-defined labels, validated metadata and identifiers here.
    static void field(String key, Object value) {
        CallLog request = CURRENT.get();
        if (request != null) request.fields.put(key, value);
    }

    static void failure(Exception error) {
        String reason = error instanceof Api.Fault fault ? fault.code
                : NestedExceptionUtils.getMostSpecificCause(error).getClass().getSimpleName();
        field("reason", reason);
        if (error instanceof IOException) field("error_code", "STORAGE_IO_ERROR");
    }

    @Override
    public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call,
            Metadata headers, ServerCallHandler<ReqT, RespT> next) {
        var request = new CallLog(call);
        var observed = new ForwardingServerCall.SimpleForwardingServerCall<>(call) {
            @Override
            public void close(Status status, Metadata trailers) {
                request.finish(isCancelled() ? Status.Code.CANCELLED : status.getCode());
                super.close(status, trailers);
            }
        };
        var listener = Contexts.interceptCall(Context.current().withValue(CURRENT, request), observed, headers, next);
        return new ForwardingServerCallListener.SimpleForwardingServerCallListener<>(listener) {
            @Override
            public void onCancel() {
                request.finish(Status.Code.CANCELLED);
                super.onCancel();
            }
        };
    }

    // gRPC serializes the listener callbacks. All Storage handlers respond synchronously in those callbacks.
    private final class CallLog {
        private final long started = System.nanoTime();
        private final ServerCall<?, ?> call;
        private final Map<String, Object> fields = new LinkedHashMap<>();
        private boolean finished;

        CallLog(ServerCall<?, ?> call) {
            this.call = call;
        }

        void finish(Status.Code code) {
            if (finished) return;
            finished = true;
            Level level = switch (code) {
                case OK -> Level.INFO;
                case INTERNAL, UNKNOWN, DATA_LOSS, UNAVAILABLE -> Level.ERROR;
                default -> fields.containsKey("error_code") ? Level.ERROR : Level.WARN;
            };
            String result = switch (code) {
                case OK -> "SUCCESS";
                case CANCELLED -> "CANCELLED";
                default -> "FAILURE";
            };
            var event = log.atLevel(level).addKeyValue("event", "grpc_request_completed")
                    .addKeyValue("result", result)
                    .addKeyValue("grpc_method", call.getMethodDescriptor().getFullMethodName())
                    .addKeyValue("grpc_status", code)
                    .addKeyValue("caller_service", caller)
                    .addKeyValue("caller_identity", plaintext ? "unverified" : "mtls")
                    .addKeyValue("transport", plaintext ? "plaintext" : "mtls")
                    .addKeyValue("duration_ms", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
                    .addKeyValue("storage_backend", backend);
            if (call.getAttributes().get(Grpc.TRANSPORT_ATTR_REMOTE_ADDR) instanceof InetSocketAddress peer) {
                event.addKeyValue("ip_address", peer.getHostString());
            }
            if (code == Status.Code.OK) fields.remove("stage");
            fields.forEach(event::addKeyValue);
            event.log("Storage gRPC request finished.");
        }
    }
}
