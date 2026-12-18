/*
 *  Copyright The WildFly Authors
 *  SPDX-License-Identifier: Apache-2.0
 */
package org.wildfly.feature.pack.grpc.test.security;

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
import org.wildfly.feature.pack.grpc.test.helloworld.GreeterGrpc;
import org.wildfly.feature.pack.grpc.test.utility.BasicCallCredentials;

import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.StatusRuntimeException;
import messages.HelloRequest;

/**
 * Same scenario as {@link RolesAllowedSecurityIdentityTest} — BASIC credentials
 * mapped to {@code @RolesAllowed} CDI authorization — but the WAR opts into
 * constraint-driven authentication with
 * {@code <proactive-authentication>false</proactive-authentication>} in
 * {@code jboss-web.xml}.
 *
 * <p>
 * Under constraint-driven authentication the servlet container does not process
 * credentials without a security constraint, so the only component that
 * authenticates the gRPC request is the subsystem's {@code GrpcElytronIdentityFilter}:
 * it triggers authentication when the request carries an {@code Authorization}
 * header and leaves anonymous requests untouched (no 401 challenge), letting
 * {@code @RolesAllowed} deny them with {@code PERMISSION_DENIED}.
 */
@RunWith(Arquillian.class)
@ServerSetup(RolesAllowedSecurityIdentityTest.ElytronRolesSetupTask.class)
@RunAsClient
public class ConstraintDrivenRolesAllowedSecurityIdentityTest {

    private static ManagedChannel channel;
    private static GreeterGrpc.GreeterBlockingStub blockingStub;

    // -------------------------------------------------------------------------
    // Deployment: same as RolesAllowedSecurityIdentityTest, but constraint-driven
    // -------------------------------------------------------------------------

    // <proactive-authentication>false</proactive-authentication> opts the WAR into
    // constraint-driven authentication: the container only authenticates when a
    // security constraint or GrpcElytronIdentityFilter requires it.
    private static final String JBOSS_WEB_XML = """
            <?xml version="1.0" encoding="UTF-8"?>
            <jboss-web>
                <security-domain>%s</security-domain>
                <proactive-authentication>false</proactive-authentication>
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
        WebArchive war = ShrinkWrap.create(WebArchive.class, "ConstraintDrivenRolesAllowedSecurityIdentityTest.war");
        war.addClasses(RolesAllowedGreeterServiceImpl.class, RoleProtectedGreetingService.class);
        war.addPackage(HelloRequest.class.getPackage());
        war.addClass(GreeterGrpc.class);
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
        channel = ManagedChannelBuilder.forTarget("127.0.0.1:8080").usePlaintext().build();
        blockingStub = GreeterGrpc.newBlockingStub(channel);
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
     * Under constraint-driven authentication the container does not process the
     * BASIC credentials itself; {@code GrpcElytronIdentityFilter} triggers the
     * authentication because the request carries an {@code Authorization} header.
     * The identity must propagate to the {@code @RolesAllowed} CDI bean.
     */
    @Test
    public void authenticatedUserWithRoleCanCallProtectedMethod() {
        final String reply = blockingStub
                .withCallCredentials(new BasicCallCredentials(
                        RolesAllowedSecurityIdentityTest.TEST_USER,
                        RolesAllowedSecurityIdentityTest.TEST_PASSWORD))
                .sayHello(HelloRequest.newBuilder().setName("WildFly").build())
                .getMessage();
        Assert.assertEquals("Secured Hello WildFly", reply);
    }

    /**
     * A request without credentials is not challenged by the filter-triggered
     * authentication: it reaches the gRPC service, where the anonymous identity
     * is denied by {@code @RolesAllowed} with {@code PERMISSION_DENIED}. A naive
     * trigger that authenticated unconditionally would instead produce the
     * container's 401 challenge and a transport-level failure.
     */
    @Test
    public void unauthenticatedCallerIsRefusedByRolesAllowed() {
        try {
            blockingStub.sayHello(HelloRequest.newBuilder().setName("WildFly").build());
            Assert.fail("Expected PERMISSION_DENIED from @RolesAllowed enforcement");
        } catch (StatusRuntimeException e) {
            Assert.assertEquals(io.grpc.Status.Code.PERMISSION_DENIED, e.getStatus().getCode());
        }
    }

    /**
     * Invalid credentials are rejected by the container with an HTTP 401
     * challenge before the gRPC call is dispatched. grpc-java surfaces that
     * as a transport-level failure — not the application-level
     * {@code PERMISSION_DENIED} produced by {@code @RolesAllowed}.
     */
    @Test
    public void invalidCredentialsAreRefusedByTheContainer() {
        try {
            blockingStub
                    .withCallCredentials(new BasicCallCredentials(
                            RolesAllowedSecurityIdentityTest.TEST_USER, "wrong-password"))
                    .sayHello(HelloRequest.newBuilder().setName("WildFly").build());
            Assert.fail("Expected the call with invalid credentials to fail");
        } catch (StatusRuntimeException e) {
            Assert.assertNotEquals(
                    "Invalid credentials must be rejected by the container, not by @RolesAllowed",
                    io.grpc.Status.Code.PERMISSION_DENIED, e.getStatus().getCode());
        }
    }
}
