/*
 *  Copyright The WildFly Authors
 *  SPDX-License-Identifier: Apache-2.0
 */
package org.wildfly.feature.pack.grpc.test.security;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.jboss.arquillian.container.test.api.Deployment;
import org.jboss.arquillian.container.test.api.RunAsClient;
import org.jboss.arquillian.junit.Arquillian;
import org.jboss.as.arquillian.api.ServerSetup;
import org.jboss.shrinkwrap.api.Archive;
import org.jboss.shrinkwrap.api.ShrinkWrap;
import org.jboss.shrinkwrap.api.asset.EmptyAsset;
import org.jboss.shrinkwrap.api.asset.StringAsset;
import org.jboss.shrinkwrap.api.spec.WebArchive;
import org.junit.AfterClass;
import org.junit.Assert;
import org.junit.BeforeClass;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.wildfly.extension.grpc.example.chat.ChatServiceGrpc;
import org.wildfly.feature.pack.grpc.test.utility.BasicCallCredentials;

import chatmessages.ChatMessage;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;

/**
 * Verifies the caller identity expectations for streaming RPCs, using a bidirectional
 * streaming service whose method body executes inside {@code ServerCallHandler.startCall()},
 * before any listener callback exists.
 *
 * <p>
 * {@code ElytronSecurityIdentityInterceptor} must wrap {@code startCall()} itself with
 * {@code SecurityIdentity.runAs()} — not just the listener callbacks it returns — for the
 * {@code @RolesAllowed} check in the service method body to see the caller's identity.
 *
 * <p>
 * The Elytron configuration (realm, role decoder, security domain, BASIC authentication
 * factory, Undertow application-security-domain) is shared with
 * {@link RolesAllowedSecurityIdentityTest}.
 */
@RunWith(Arquillian.class)
@ServerSetup(RolesAllowedSecurityIdentityTest.ElytronRolesSetupTask.class)
@RunAsClient
public class StreamingRolesAllowedSecurityIdentityTest {

    private static ManagedChannel channel;
    private static ChatServiceGrpc.ChatServiceStub asyncStub;

    // -------------------------------------------------------------------------
    // Deployment: CDI-enabled WAR with security domain and a bidi streaming service
    // -------------------------------------------------------------------------

    private static final String JBOSS_WEB_XML = """
            <?xml version="1.0" encoding="UTF-8"?>
            <jboss-web>
                <security-domain>%s</security-domain>
            </jboss-web>
            """.formatted(RolesAllowedSecurityIdentityTest.DOMAIN_NAME);

    private static final String WEB_XML = """
            <?xml version="1.0" encoding="UTF-8"?>
            <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                <login-config>
                    <auth-method>BASIC</auth-method>
                    <realm-name>%s</realm-name>
                </login-config>
            </web-app>
            """.formatted(RolesAllowedSecurityIdentityTest.REALM_NAME);

    @Deployment
    public static Archive<?> createTestArchive() {
        WebArchive war = ShrinkWrap.create(WebArchive.class, "StreamingRolesAllowedSecurityIdentityTest.war");
        war.addClasses(RolesAllowedChatServiceImpl.class, RoleProtectedGreetingService.class);
        war.addClass(ChatServiceGrpc.class);
        war.addPackage(ChatMessage.class.getPackage());
        // beans.xml enables CDI — required for @Inject and @RolesAllowed CDI interceptor
        war.addAsWebInfResource(EmptyAsset.INSTANCE, "beans.xml");
        war.addAsWebInfResource(new StringAsset(WEB_XML), "web.xml");
        war.addAsWebInfResource(new StringAsset(JBOSS_WEB_XML), "jboss-web.xml");
        return war;
    }

    // -------------------------------------------------------------------------
    // Channel lifecycle
    // -------------------------------------------------------------------------

    @BeforeClass
    public static void beforeClass() {
        channel = ManagedChannelBuilder.forAddress("127.0.0.1", 8080).usePlaintext().build();
        asyncStub = ChatServiceGrpc.newStub(channel);
    }

    @AfterClass
    public static void afterClass() throws Exception {
        if (channel != null) {
            channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    // -------------------------------------------------------------------------
    // Tests
    // -------------------------------------------------------------------------

    /**
     * {@code alice} carries the {@code grpc-user} role, so both {@code @RolesAllowed}
     * probes succeed: the one in the service method body (executed inside
     * {@code startCall()}) and the one in the request-observer callbacks.
     */
    @Test
    public void authenticatedUserSeesIdentityInStreamingMethodBody() throws Exception {
        final List<String> replies = new ArrayList<>();
        final List<Throwable> errors = new ArrayList<>();
        final CountDownLatch completed = new CountDownLatch(1);
        final StreamObserver<ChatMessage> requestObserver = asyncStub
                .withCallCredentials(new BasicCallCredentials(
                        RolesAllowedSecurityIdentityTest.TEST_USER,
                        RolesAllowedSecurityIdentityTest.TEST_PASSWORD))
                .chat(new StreamObserver<ChatMessage>() {
                    @Override
                    public void onNext(ChatMessage message) {
                        replies.add(message.getMessage());
                    }

                    @Override
                    public void onError(Throwable t) {
                        errors.add(t);
                        completed.countDown();
                    }

                    @Override
                    public void onCompleted() {
                        completed.countDown();
                    }
                });
        requestObserver.onNext(ChatMessage.newBuilder().setMessage("WildFly").build());
        requestObserver.onCompleted();

        Assert.assertTrue("gRPC call did not complete in time", completed.await(10, TimeUnit.SECONDS));
        Assert.assertTrue("Unexpected stream error: " + errors, errors.isEmpty());
        Assert.assertEquals(Arrays.asList("Secured Hello startCall", "Secured Hello onNext WildFly"), replies);
    }

    /**
     * An unauthenticated caller has no roles, so the {@code @RolesAllowed} check in the
     * service method body denies access. The denial must surface as a
     * {@code PERMISSION_DENIED} error prefixed with {@code "startCall:"} — proving the
     * check ran (and was evaluated against the anonymous identity) inside
     * {@code startCall()}, not only in the listener callbacks.
     */
    @Test
    public void unauthenticatedCallerIsRefusedInStreamingMethodBody() throws Exception {
        final List<Throwable> errors = new ArrayList<>();
        final CountDownLatch completed = new CountDownLatch(1);
        final StreamObserver<ChatMessage> requestObserver = asyncStub
                .chat(new StreamObserver<ChatMessage>() {
                    @Override
                    public void onNext(ChatMessage message) {
                        completed.countDown();
                    }

                    @Override
                    public void onError(Throwable t) {
                        errors.add(t);
                        completed.countDown();
                    }

                    @Override
                    public void onCompleted() {
                        completed.countDown();
                    }
                });
        requestObserver.onNext(ChatMessage.newBuilder().setMessage("WildFly").build());
        requestObserver.onCompleted();

        Assert.assertTrue("gRPC call did not complete in time", completed.await(10, TimeUnit.SECONDS));
        Assert.assertEquals(1, errors.size());
        final Throwable error = errors.get(0);
        Assert.assertTrue("Expected StatusRuntimeException, got: " + error,
                error instanceof StatusRuntimeException);
        final StatusRuntimeException status = (StatusRuntimeException) error;
        Assert.assertEquals(Status.Code.PERMISSION_DENIED, status.getStatus().getCode());
        Assert.assertTrue("Denial must originate from the startCall probe: "
                + status.getStatus().getDescription(),
                status.getStatus().getDescription().startsWith("startCall: "));
    }
}
