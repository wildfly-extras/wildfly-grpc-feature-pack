/*
 *  Copyright The WildFly Authors
 *  SPDX-License-Identifier: Apache-2.0
 */
package org.wildfly.feature.pack.grpc.test.security;

import jakarta.enterprise.context.Dependent;
import jakarta.inject.Inject;

import org.wildfly.extension.grpc.example.chat.ChatServiceGrpc;

import chatmessages.ChatMessage;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;

/**
 * Bidirectional streaming gRPC service that probes the caller's {@code @RolesAllowed}
 * identity at two distinct points:
 *
 * <ul>
 * <li>inside the service method body — gRPC executes it inside
 * {@code ServerCallHandler.startCall()}, before any listener callback exists, so it only
 * sees the caller identity because {@code ElytronSecurityIdentityInterceptor} wraps
 * {@code startCall()} with {@code SecurityIdentity.runAs()}. A denial at this point is
 * reported as a {@code PERMISSION_DENIED} error whose description is prefixed with
 * {@code "startCall: "}</li>
 * <li>inside the request-observer callbacks — those execute from the wrapped listener
 * callbacks ({@code onMessage}/{@code onHalfClose}) and are prefixed with
 * {@code "onNext: "}</li>
 * </ul>
 */
@Dependent
public class RolesAllowedChatServiceImpl extends ChatServiceGrpc.ChatServiceImplBase {

    @Inject
    RoleProtectedGreetingService greetingService;

    @Override
    public StreamObserver<ChatMessage> chat(final StreamObserver<ChatMessage> responseObserver) {
        // Probe 1: executes inside startCall(), before any listener callback exists.
        final String startCallReply;
        try {
            startCallReply = greetingService.greet("startCall");
        } catch (SecurityException e) {
            responseObserver.onError(Status.PERMISSION_DENIED
                    .withDescription("startCall: " + e.getMessage()).asRuntimeException());
            return noopObserver();
        }
        responseObserver.onNext(ChatMessage.newBuilder().setMessage(startCallReply).build());
        return new StreamObserver<ChatMessage>() {
            // Probe 2: executes from the wrapped onMessage listener callback.
            @Override
            public void onNext(ChatMessage request) {
                try {
                    final String reply = greetingService.greet("onNext");
                    responseObserver.onNext(ChatMessage.newBuilder()
                            .setMessage(reply + " " + request.getMessage()).build());
                } catch (SecurityException e) {
                    responseObserver.onError(Status.PERMISSION_DENIED
                            .withDescription("onNext: " + e.getMessage()).asRuntimeException());
                }
            }

            @Override
            public void onError(Throwable t) {
                responseObserver.onError(t);
            }

            @Override
            public void onCompleted() {
                responseObserver.onCompleted();
            }
        };
    }

    private static StreamObserver<ChatMessage> noopObserver() {
        return new StreamObserver<ChatMessage>() {
            @Override
            public void onNext(ChatMessage request) {
            }

            @Override
            public void onError(Throwable t) {
            }

            @Override
            public void onCompleted() {
            }
        };
    }
}
