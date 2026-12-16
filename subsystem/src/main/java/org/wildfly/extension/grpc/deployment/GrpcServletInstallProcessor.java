/*
 *  Copyright The WildFly Authors
 *  SPDX-License-Identifier: Apache-2.0
 */
package org.wildfly.extension.grpc.deployment;

import static org.wildfly.extension.grpc._private.GrpcLogger.LOGGER;

import java.util.List;

import jakarta.servlet.DispatcherType;

import org.jboss.as.server.deployment.DeploymentPhaseContext;
import org.jboss.as.server.deployment.DeploymentUnit;
import org.jboss.as.server.deployment.DeploymentUnitProcessor;
import org.wildfly.extension.grpc.GrpcElytronIdentityFilter;
import org.wildfly.extension.undertow.deployment.UndertowAttachments;

import io.grpc.BindableService;
import io.grpc.servlet.jakarta.GrpcServlet;
import io.grpc.servlet.jakarta.ServletServerBuilder;
import io.grpc.util.MutableHandlerRegistry;
import io.undertow.servlet.Servlets;
import io.undertow.servlet.util.ImmediateInstanceFactory;

/**
 * Deployment unit processor that embeds a {@link GrpcServlet} into each WAR that
 * contains gRPC services. Runs at {@code POST_MODULE} after {@link GrpcDeploymentProcessor}
 * has discovered the services.
 * <p>
 * Adding the servlet directly to the WAR's handler chain means WildFly's normal
 * deployment pipeline — including {@code ElytronContextAssociationHandler} — runs
 * for every gRPC request, making per-WAR security domains work without any custom
 * security infrastructure in the gRPC subsystem.
 * <p>
 * The processor makes no security-policy decisions: the deployment's configured
 * authentication mode is respected. Under constraint-driven authentication
 * ({@code <proactive-authentication>false</proactive-authentication>} in
 * {@code jboss-web.xml}), {@link GrpcElytronIdentityFilter} triggers authentication
 * itself for gRPC requests that carry credentials.
 */
public class GrpcServletInstallProcessor implements DeploymentUnitProcessor {

    private final int maxInboundMessageSize;
    private final int maxInboundMetadataSize;

    public GrpcServletInstallProcessor(int maxInboundMessageSize, int maxInboundMetadataSize) {
        this.maxInboundMessageSize = maxInboundMessageSize;
        this.maxInboundMetadataSize = maxInboundMetadataSize;
    }

    @Override
    public void deploy(DeploymentPhaseContext phaseContext) {
        final DeploymentUnit deploymentUnit = phaseContext.getDeploymentUnit();
        final List<Class<? extends BindableService>> services = deploymentUnit
                .getAttachment(GrpcDeploymentAttachments.GRPC_BINDABLE_SERVICES);

        if (services == null || services.isEmpty()) {
            return;
        }

        final MutableHandlerRegistry registry = new MutableHandlerRegistry();
        final GrpcServlet grpcServlet = new ServletServerBuilder()
                .maxInboundMessageSize(maxInboundMessageSize)
                .maxInboundMetadataSize(maxInboundMetadataSize)
                .fallbackHandlerRegistry(registry)
                .buildServlet();

        deploymentUnit.addToAttachmentList(UndertowAttachments.UNDERTOW_SERVLET_EXTENSIONS,
                (deploymentInfo, servletContext) -> {
                    deploymentInfo.addServlet(
                            Servlets.servlet("grpc", GrpcServlet.class, new ImmediateInstanceFactory<>(grpcServlet))
                                    .addMapping("/grpc-dispatch/*")
                                    .setAsyncSupported(true));
                    deploymentInfo.addFilter(Servlets.filter("grpc-elytron-identity",
                            GrpcElytronIdentityFilter.class,
                            new ImmediateInstanceFactory<>(new GrpcElytronIdentityFilter()))
                            .setAsyncSupported(true));
                    deploymentInfo.addFilterUrlMapping("grpc-elytron-identity", "/grpc-dispatch/*",
                            DispatcherType.REQUEST);
                });

        deploymentUnit.putAttachment(GrpcDeploymentAttachments.GRPC_HANDLER_REGISTRY, registry);
        LOGGER.debugf("Installed gRPC servlet in WAR %s", deploymentUnit.getName());
    }

    @Override
    public void undeploy(DeploymentUnit context) {
    }
}
