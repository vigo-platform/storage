package ir.vigoapp.storage;

import io.grpc.*;
import java.net.InetSocketAddress;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import javax.net.ssl.SSLSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Restricts the gRPC port to trusted backend callers.
 *
 * <p>Production requires mutual TLS plus an exact URI SAN for the calling
 * service. A plaintext mode exists only for local development and is refused
 * unless the {@code dev} profile is active and the flag is set explicitly, so an
 * internal port can never be opened by accident.
 */
final class CallerIdentityInterceptor implements ServerInterceptor {
    private static final Logger log = LoggerFactory.getLogger(CallerIdentityInterceptor.class);
    private final String allowedUri;
    private final boolean developmentPlaintext;

    CallerIdentityInterceptor(String allowedUri, boolean developmentPlaintext) {
        this.allowedUri = allowedUri; this.developmentPlaintext = developmentPlaintext;
    }

    @Override
    public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call,
                                                                 Metadata headers,
                                                                 ServerCallHandler<ReqT, RespT> next) {
        if (developmentPlaintext) return next.startCall(call, headers);
        try {
            SSLSession session = call.getAttributes().get(Grpc.TRANSPORT_ATTR_SSL_SESSION);
            if (session == null) throw new SecurityException();
            var certificate = (X509Certificate) session.getPeerCertificates()[0];
            certificate.checkValidity();
            var sans = certificate.getSubjectAlternativeNames();
            boolean allowed = sans != null && sans.stream()
                    .anyMatch(s -> Integer.valueOf(6).equals(s.get(0)) && allowedUri.equals(s.get(1)));
            if (!allowed) throw new SecurityException();
        } catch (Exception e) {
            var event = log.atWarn().addKeyValue("event", "grpc_access_denied").addKeyValue("result", "REJECTED")
                    .addKeyValue("grpc_method", call.getMethodDescriptor().getFullMethodName())
                    .addKeyValue("grpc_status", Status.Code.PERMISSION_DENIED)
                    .addKeyValue("caller_service", "unverified").addKeyValue("transport", "mtls")
                    .addKeyValue("reason", "trusted_service_identity_required");
            if (call.getAttributes().get(Grpc.TRANSPORT_ATTR_REMOTE_ADDR) instanceof InetSocketAddress peer) {
                event.addKeyValue("ip_address", peer.getHostString());
            }
            event.log("Storage gRPC request rejected by the service access policy.");
            call.close(Status.PERMISSION_DENIED.withDescription("Trusted service identity required"), new Metadata());
            return new ServerCall.Listener<>() { };
        }
        return next.startCall(call, headers);
    }

    static boolean devPlaintext(org.springframework.core.env.Environment env) {
        boolean flag = env.getProperty("storage.grpc.dev-plaintext-enabled", Boolean.class, false);
        boolean dev = Arrays.asList(env.getActiveProfiles()).contains("dev");
        if (flag && !dev) throw new IllegalStateException("Plaintext gRPC requires the dev profile");
        return flag;
    }
}
