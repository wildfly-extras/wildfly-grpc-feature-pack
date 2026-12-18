/*
 *  Copyright The WildFly Authors
 *  SPDX-License-Identifier: Apache-2.0
 */
package org.wildfly.extension.grpc;

import static org.wildfly.extension.grpc._private.GrpcLogger.LOGGER;

import java.io.IOException;
import java.lang.reflect.Method;
import java.security.cert.Certificate;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.Set;

import javax.net.ssl.SSLPeerUnverifiedException;

import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.FilterConfig;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;

import org.wildfly.security.auth.server.FlexibleIdentityAssociation;
import org.wildfly.security.auth.server.SecurityDomain;
import org.wildfly.security.auth.server.SecurityIdentity;

import io.undertow.security.api.SecurityContext;
import io.undertow.security.idm.Account;
import io.undertow.server.HttpServerExchange;
import io.undertow.server.RenegotiationRequiredException;
import io.undertow.server.SSLSessionInfo;
import io.undertow.servlet.spec.HttpServletRequestImpl;
import io.undertow.util.Headers;

/**
 * Bridges the identity authenticated by the servlet container to one gRPC request.
 *
 * <p>
 * Under WildFly's default proactive authentication the request is already
 * authenticated when this filter runs. When the deployment opts into
 * constraint-driven authentication ({@code <proactive-authentication>false</proactive-authentication>}
 * in {@code jboss-web.xml}), this filter triggers servlet-container authentication
 * itself — but only when the request carries credentials, so anonymous callers are
 * never challenged and can be denied by application-level authorization
 * ({@code @RolesAllowed}). An identity authenticated here is re-associated with the
 * request's {@code FlexibleIdentityAssociation} so that
 * {@code SecurityDomain.getCurrent().getCurrentSecurityIdentity()} below returns it
 * ({@code ElytronRunAsHandler}, which normally performs that association, already
 * wrapped the filter chain with the pre-authentication identity).
 */
public final class GrpcElytronIdentityFilter implements Filter {

    @Override
    public void init(final FilterConfig filterConfig) {
    }

    @Override
    public void doFilter(final ServletRequest request, final ServletResponse response,
            final FilterChain chain) throws IOException, ServletException {
        if (!(request instanceof HttpServletRequest httpRequest)) {
            chain.doFilter(request, response);
            return;
        }

        if (!triggerAuthentication(httpRequest)) {
            // Authentication failed: the security context has already sent a challenge
            // (401/403) and committed the response. Do not dispatch the gRPC call.
            return;
        }

        final SecurityDomain domain = SecurityDomain.getCurrent();
        final SecurityIdentity identity = domain == null ? null : domain.getCurrentSecurityIdentity();
        if (identity == null) {
            chain.doFilter(request, response);
            return;
        }

        final String token = GrpcElytronIdentityContext.register(identity);
        final HttpServletRequest wrappedRequest = new TokenRequestWrapper(httpRequest, token);
        boolean async = false;
        try {
            chain.doFilter(wrappedRequest, response);
            async = wrappedRequest.isAsyncStarted();
            if (async) {
                wrappedRequest.getAsyncContext().addListener(new TokenCleanupListener(token));
            }
        } finally {
            if (!async) {
                GrpcElytronIdentityContext.discard(token);
            }
        }
    }

    @Override
    public void destroy() {
    }

    /**
     * Triggers servlet-container authentication when the request carries authentication
     * evidence but has not been authenticated yet. This is a no-op when the WAR has no
     * security domain, or when the request is already authenticated (proactive
     * authentication, the WildFly default). Anonymous requests are left untouched so
     * that application-level authorization (e.g. {@code @RolesAllowed}) can deny them.
     *
     * @return {@code true} if the request may proceed down the filter chain.
     */
    private static boolean triggerAuthentication(final HttpServletRequest request) {
        final HttpServerExchange exchange = exchange(request);
        if (exchange == null) {
            return true;
        }
        final SecurityContext securityContext = exchange.getSecurityContext();
        if (securityContext == null || securityContext.isAuthenticated()) {
            return true;
        }
        // The container has already responded (e.g. a challenge sent by proactive
        // authentication for invalid credentials): leave the request alone.
        if (exchange.isResponseStarted()) {
            return true;
        }
        if (!hasAuthenticationEvidence(exchange)) {
            return true;
        }
        securityContext.setAuthenticationRequired();
        // On failure the security context has sent a challenge (401/403) and
        // committed the response — the caller must not continue the chain.
        final boolean authenticated = securityContext.authenticate();
        if (authenticated && securityContext.isAuthenticated()) {
            associateAuthenticatedIdentity(securityContext);
        }
        return authenticated;
    }

    /**
     * Associates the identity authenticated by this filter with the security context's
     * {@link FlexibleIdentityAssociation}.
     *
     * <p>
     * When authentication completes mid-request, elytron-web sets the authenticated
     * {@code Account} on the security context but does not update its identity
     * association: that is only done by {@code ElytronRunAsHandler}, which runs before
     * the servlet filter chain. Without this repair, {@code ElytronRunAsHandler} would
     * have wrapped the filter chain in the association created from the anonymous
     * identity, and {@code SecurityDomain.getCurrent().getCurrentSecurityIdentity()}
     * below would keep returning the anonymous identity for the remainder of the
     * request.
     */
    private static void associateAuthenticatedIdentity(final SecurityContext securityContext) {
        final Account account = securityContext.getAuthenticatedAccount();
        if (account == null) {
            return;
        }
        final SecurityIdentity identity = invokeAccessor(account, "getSecurityIdentity", SecurityIdentity.class);
        final FlexibleIdentityAssociation association = invokeAccessor(securityContext, "getFlexibleIdentityAssociation",
                FlexibleIdentityAssociation.class);
        if (identity != null && association != null) {
            association.setIdentity(identity);
        }
    }

    /**
     * Invokes a no-arg accessor declared anywhere in the type hierarchy of the target.
     * The accessors used to repair the identity association ({@code ElytronAccount#getSecurityIdentity()}
     * and {@code SecurityContextImpl#getFlexibleIdentityAssociation()}) are
     * package-private in elytron-web, so they are looked up reflectively. If the
     * lookup fails, the authenticated identity stays anonymous on the request thread —
     * a safe failure mode: application-level authorization (e.g. {@code @RolesAllowed})
     * denies anonymous identities.
     */
    private static <T> T invokeAccessor(final Object target, final String name, final Class<T> type) {
        for (Class<?> c = target.getClass(); c != null; c = c.getSuperclass()) {
            for (final Method method : c.getDeclaredMethods()) {
                if (name.equals(method.getName()) && method.getParameterCount() == 0
                        && type.isAssignableFrom(method.getReturnType())) {
                    try {
                        method.setAccessible(true);
                        return type.cast(method.invoke(target));
                    } catch (final ReflectiveOperationException e) {
                        LOGGER.tracef(e, "Failed to invoke %s#%s", target.getClass().getName(), name);
                        return null;
                    }
                }
            }
        }
        LOGGER.tracef("Method %s returning %s not found on %s", name, type.getName(), target.getClass().getName());
        return null;
    }

    /**
     * @return {@code true} if the request carries credentials: an HTTP
     *             {@code Authorization} header (BASIC, Bearer, ...) or TLS client
     *             certificates (mutual TLS).
     */
    private static boolean hasAuthenticationEvidence(final HttpServerExchange exchange) {
        if (exchange.getRequestHeaders().getFirst(Headers.AUTHORIZATION) != null) {
            return true;
        }
        // A one-way TLS connection also has an SSLSessionInfo but no peer
        // certificates, so probe the certificates, not the session presence.
        final SSLSessionInfo sslSessionInfo = exchange.getConnection().getSslSessionInfo();
        if (sslSessionInfo == null) {
            return false;
        }
        try {
            final Certificate[] peerCertificates = sslSessionInfo.getPeerCertificates();
            return peerCertificates != null && peerCertificates.length > 0;
        } catch (SSLPeerUnverifiedException | RenegotiationRequiredException e) {
            // No client certificate was provided (one-way TLS, or optional client
            // auth where the client sent none).
            return false;
        }
    }

    private static HttpServerExchange exchange(final ServletRequest request) {
        // Unwrap any HttpServletRequestWrapper (another filter may have wrapped the
        // request) to reach the Undertow request that exposes the exchange.
        ServletRequest current = request;
        while (current instanceof HttpServletRequestWrapper wrapper) {
            current = wrapper.getRequest();
        }
        return current instanceof HttpServletRequestImpl impl ? impl.getExchange() : null;
    }

    private static final class TokenCleanupListener implements AsyncListener {

        private final String token;

        private TokenCleanupListener(final String token) {
            this.token = token;
        }

        @Override
        public void onComplete(final AsyncEvent event) {
            GrpcElytronIdentityContext.discard(token);
        }

        @Override
        public void onTimeout(final AsyncEvent event) {
            GrpcElytronIdentityContext.discard(token);
        }

        @Override
        public void onError(final AsyncEvent event) {
            GrpcElytronIdentityContext.discard(token);
        }

        @Override
        public void onStartAsync(final AsyncEvent event) {
        }
    }

    private static final class TokenRequestWrapper extends HttpServletRequestWrapper {

        private final String token;

        private TokenRequestWrapper(final HttpServletRequest request, final String token) {
            super(request);
            this.token = token;
        }

        @Override
        public String getHeader(final String name) {
            return GrpcElytronIdentityContext.HEADER_NAME.equalsIgnoreCase(name)
                    ? token
                    : super.getHeader(name);
        }

        @Override
        public Enumeration<String> getHeaders(final String name) {
            return GrpcElytronIdentityContext.HEADER_NAME.equalsIgnoreCase(name)
                    ? Collections.enumeration(Collections.singleton(token))
                    : super.getHeaders(name);
        }

        @Override
        public Enumeration<String> getHeaderNames() {
            final Set<String> names = new LinkedHashSet<>();
            final Enumeration<String> headers = super.getHeaderNames();
            while (headers.hasMoreElements()) {
                final String name = headers.nextElement();
                if (!GrpcElytronIdentityContext.HEADER_NAME.equalsIgnoreCase(name)) {
                    names.add(name);
                }
            }
            names.add(GrpcElytronIdentityContext.HEADER_NAME);
            return Collections.enumeration(names);
        }
    }
}
