/*
 *  Copyright The WildFly Authors
 *  SPDX-License-Identifier: Apache-2.0
 */
package org.wildfly.feature.pack.grpc.test.security;

import java.io.InputStream;
import java.security.KeyStore;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.KeyManagerFactory;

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
import org.wildfly.feature.pack.grpc.test.helloworld.TwowaySecureHelloWorldTest;

import io.grpc.ChannelCredentials;
import io.grpc.Grpc;
import io.grpc.ManagedChannel;
import io.grpc.TlsChannelCredentials;
import messages.HelloReply;
import messages.HelloRequest;

/**
 * Same scenario as {@link MutualTlsElytronSecurityIdentityTest} — mTLS client
 * certificate mapped to {@code @RolesAllowed} CDI authorization — but the WAR
 * opts into constraint-driven authentication with
 * {@code <proactive-authentication>false</proactive-authentication>} in
 * {@code jboss-web.xml}.
 *
 * <p>
 * This exercises the TLS client-certificate evidence branch of
 * {@code GrpcElytronIdentityFilter}: under constraint-driven authentication the
 * filter detects the peer certificates of the TLS connection and triggers the
 * {@code CLIENT_CERT} mechanism for them.
 */
@RunWith(Arquillian.class)
@ServerSetup({
        TwowaySecureHelloWorldTest.MutualTlsServerSetupTask.class,
        MutualTlsElytronSecurityIdentityTest.ElytronMutualTlsSetupTask.class
})
@RunAsClient
public class ConstraintDrivenMutualTlsSecurityIdentityTest {

    private static final String TARGET_HOST = "127.0.0.1";
    private static final int SECURE_PORT = 8443;

    private static ManagedChannel channel;
    private static GreeterGrpc.GreeterBlockingStub blockingStub;

    // -------------------------------------------------------------------------
    // Deployment: same as MutualTlsElytronSecurityIdentityTest, but constraint-driven
    // -------------------------------------------------------------------------

    private static final String JBOSS_WEB_XML = """
            <?xml version="1.0" encoding="UTF-8"?>
            <jboss-web>
                <security-domain>%s</security-domain>
                <proactive-authentication>false</proactive-authentication>
            </jboss-web>
            """.formatted(MutualTlsElytronSecurityIdentityTest.DOMAIN_NAME);

    private static final String WEB_XML = """
            <?xml version="1.0" encoding="UTF-8"?>
            <web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
                <login-config>
                    <auth-method>CLIENT-CERT</auth-method>
                    <realm-name>%s</realm-name>
                </login-config>
            </web-app>
            """.formatted(MutualTlsElytronSecurityIdentityTest.DOMAIN_NAME);

    @Deployment
    public static Archive<?> createTestArchive() {
        WebArchive war = ShrinkWrap.create(WebArchive.class, "ConstraintDrivenMutualTlsSecurityIdentityTest.war");
        war.addClasses(RolesAllowedGreeterServiceImpl.class, RoleProtectedGreetingService.class);
        war.addPackage(HelloRequest.class.getPackage());
        war.addClass(GreeterGrpc.class);
        war.addAsWebInfResource(new StringAsset(WEB_XML), "web.xml");
        war.addAsWebInfResource(new StringAsset(JBOSS_WEB_XML), "jboss-web.xml");
        war.addAsWebInfResource(EmptyAsset.INSTANCE, "beans.xml");
        return war;
    }

    // -------------------------------------------------------------------------
    // Channel lifecycle: mTLS (same as MutualTlsElytronSecurityIdentityTest)
    // -------------------------------------------------------------------------

    @BeforeClass
    public static void beforeClass() throws Exception {
        ClassLoader classLoader = ConstraintDrivenMutualTlsSecurityIdentityTest.class.getClassLoader();

        KeyStore clientKeyStore = KeyStore.getInstance("PKCS12");
        try (InputStream clientKeyStoreStream = classLoader.getResourceAsStream("client.keystore.p12")) {
            clientKeyStore.load(clientKeyStoreStream, "secret".toCharArray());
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(clientKeyStore, "secret".toCharArray());

        try (InputStream trustStore = classLoader.getResourceAsStream("client.truststore.pem")) {
            ChannelCredentials creds = TlsChannelCredentials.newBuilder()
                    .trustManager(trustStore)
                    .keyManager(kmf.getKeyManagers())
                    .build();
            channel = Grpc.newChannelBuilderForAddress(TARGET_HOST, SECURE_PORT, creds).build();
        }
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
     * Verifies that under constraint-driven authentication the filter detects the
     * TLS client certificates as authentication evidence and triggers the
     * {@code CLIENT_CERT} mechanism, mapping the certificate CN ({@code "client"})
     * to the {@code grpc-user} role for the {@code @RolesAllowed} CDI bean.
     */
    @Test
    public void clientCertificateIdentityAuthorizesCdiBean() {
        HelloReply reply = blockingStub.sayHello(HelloRequest.newBuilder().setName("test").build());
        Assert.assertEquals(
                "The gRPC service must authorize the client certificate identity in CDI",
                "Secured Hello test", reply.getMessage());
    }
}
