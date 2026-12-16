# Security and Identity Propagation for gRPC Services

## Background

Regular WildFly servlet deployments receive security identity propagation automatically:
`ElytronContextAssociationHandler` authenticates the HTTP request and wraps the handler
chain with `SecurityIdentity.runAs()` so that any code executing on the request thread can
call `SecurityDomain.getCurrent().getCurrentSecurityIdentity()` and get the caller's identity.

In the servlet-based gRPC architecture, each WAR that contains gRPC services gets a
`GrpcServlet` embedded directly into the WAR's deployment. Because the gRPC servlet lives
inside the WAR's handler chain, WildFly's normal security pipeline — including
`ElytronContextAssociationHandler` — runs for every gRPC request. However, gRPC service
methods execute on a gRPC executor thread, not the Undertow request thread, so the
Elytron security context is not automatically available to service code. The subsystem
bridges this gap through two cooperating components.

---

## Configuration

Security is configured **per-WAR**, using WildFly's standard Undertow security model.
No subsystem-level security attribute is needed.

### 1. Configure an Elytron security domain

Create an Elytron realm, security domain, and HTTP authentication factory:

```
# Create a filesystem realm with users
/subsystem=elytron/filesystem-realm=grpc-realm:add(path=grpc-realm, relative-to=jboss.server.data.dir)
/subsystem=elytron/filesystem-realm=grpc-realm:add-identity(identity=alice)
/subsystem=elytron/filesystem-realm=grpc-realm:set-password(identity=alice, clear={password=secret})
/subsystem=elytron/filesystem-realm=grpc-realm:add-identity-attribute(identity=alice, name=groups, value=[grpc-user])

# Create a security domain with a role decoder
/subsystem=elytron/simple-role-decoder=grpc-role-decoder:add(attribute=groups)
/subsystem=elytron/security-domain=grpc-domain:add(
    default-realm=grpc-realm,
    realms=[{realm=grpc-realm, role-decoder=grpc-role-decoder}],
    permission-mapper=default-permission-mapper)

# Create an HTTP authentication factory with BASIC mechanism
/subsystem=elytron/http-authentication-factory=grpc-http-auth:add(
    http-server-mechanism-factory=global,
    security-domain=grpc-domain,
    mechanism-configurations=[{
        mechanism-name=BASIC,
        mechanism-realm-configurations=[{realm-name=grpc-realm}]
    }])
```

### 2. Map an Undertow application-security-domain

Wire the HTTP authentication factory into Undertow. Setting `override-deployment-config=true`
makes the WAR use the Elytron `http-authentication-factory` instead of the deployment's own
login configuration:

```
/subsystem=undertow/application-security-domain=grpc-domain:add(
    http-authentication-factory=grpc-http-auth,
    override-deployment-config=true)
```

WildFly authenticates **proactively** by default (the servlet container's
`proactive-authentication` attribute defaults to `true`), so credentials in HTTP headers
(including gRPC metadata) are processed on every request, even without
`<security-constraint>` elements. A deployment can opt out with
`<proactive-authentication>false</proactive-authentication>` in `jboss-web.xml`
(constraint-driven authentication) — in that case, the subsystem's servlet filter
authenticates a gRPC request itself whenever it carries credentials (see
[How Identity Is Propagated](#how-identity-is-propagated)).

### 3. Declare the security domain in the WAR

Add a `jboss-web.xml` to the WAR's `WEB-INF/`:

```xml
<?xml version="1.0" encoding="UTF-8"?>
<jboss-web>
    <security-domain>grpc-domain</security-domain>
</jboss-web>
```

And a `web.xml` with a `<login-config>`:

```xml
<?xml version="1.0" encoding="UTF-8"?>
<web-app xmlns="https://jakarta.ee/xml/ns/jakartaee" version="6.0">
    <login-config>
        <auth-method>BASIC</auth-method>
        <realm-name>grpc-realm</realm-name>
    </login-config>
</web-app>
```

This is the same configuration used for any WildFly servlet deployment — nothing
gRPC-specific is required.

---

## How Identity Is Propagated

When a WAR has a security domain configured, two components cooperate to bridge the
authenticated identity from the Undertow request thread to the gRPC executor thread:

### 1. Servlet Filter (`GrpcElytronIdentityFilter`)

`GrpcServletInstallProcessor` installs a servlet filter mapped to the embedded gRPC
servlet (`/grpc-dispatch/*`). The filter runs on the Undertow request thread, **inside**
the scope of `ElytronRunAsHandler`, so `SecurityDomain.getCurrent()` returns the caller's
authenticated identity.

The filter:
1. Under constraint-driven authentication
   (`<proactive-authentication>false</proactive-authentication>` in `jboss-web.xml`),
   triggers servlet-container authentication when the request carries credentials —
   an HTTP `Authorization` header (BASIC, Bearer, ...) or TLS client certificates.
   Requests without credentials are left untouched, so anonymous callers are never
   challenged and application-level authorization (e.g. `@RolesAllowed`) denies them.
   If authentication fails, the container's 401/403 challenge is returned and the
   gRPC call is not dispatched.
2. Reads the identity from `SecurityDomain.getCurrent().getCurrentSecurityIdentity()`
3. Registers it under an unguessable, one-time token
4. Wraps the servlet request to add that token as an internal gRPC metadata header
5. Removes the token when the asynchronous request completes, times out, or fails

The token is scoped to an HTTP request, rather than a connection. This preserves isolation
between callers whose HTTP/2 streams share one TCP connection.

### 2. `ElytronSecurityIdentityInterceptor`

A built-in gRPC `ServerInterceptor` that runs on every inbound call. It:

1. Claims the identity using the one-time token from the internal request metadata
2. Wraps `startCall()` and all listener callbacks (`onMessage`, `onHalfClose`, `onCancel`,
   `onComplete`, `onReady`) with `SecurityIdentity.runAs()` so that:
   - `SecurityDomain.getCurrent().getCurrentSecurityIdentity()` returns the identity on
     gRPC executor threads
   - `@RolesAllowed` CDI interceptors work transparently
   - EJBs called from gRPC services see the correct security context

For unauthenticated requests where no identity is found, the interceptor passes through
without wrapping.

---

## Which Code Sees the Caller Identity

The bridge associates the identity around **`startCall()`** and around individual
**listener callbacks** (`onMessage`, `onHalfClose`, `onReady`, `onCancel`, `onComplete`).
gRPC invokes those on a shared gRPC executor thread — not the Undertow request thread —
and each `runAs()` wrapper restores the previous (anonymous) identity when the
invocation returns, so executor threads never retain a caller's identity between
invocations.

Wrapping `startCall()` matters because where the *initial service method invocation*
happens depends on the RPC type (`io.grpc.stub.ServerCalls` invokes it from different
callbacks):

- **Unary and server-streaming**: the service method executes from `onHalfClose` (after
  the single request message has arrived) — a wrapped listener callback.
- **Client-streaming and bidirectional**: the service method executes during
  `startCall` (it *returns* the request `StreamObserver`), before any listener callback
  exists — hence the explicit `runAs()` around `startCall()`.

In both cases the service method sees that RPC's caller identity.

| Invocation point | When it happens | Caller identity visible? |
|---|---|---|
| Service construction, CDI initialization, `bindService()` | Deployment setup | No — no request caller exists |
| Application interceptor `interceptCall()` | A particular RPC's headers have arrived (on a gRPC executor thread) | Yes — executes inside the bridge's wrapped `startCall()` |
| Initial service method invocation — all RPC types | `onHalfClose` (unary, server-streaming) or inside `startCall()` (client-streaming, bidirectional) | Yes — that RPC's caller identity |
| Request `StreamObserver` callbacks (`onNext`, `onError`, `onCompleted`) of the observer returned by the service method | Messages arrive, input completes or fails | Yes — driven by the wrapped `onMessage`/`onHalfClose` listener callbacks |
| Readiness, cancellation and completion callbacks (`onReady`, `onCancel`, `onComplete`) | During processing or termination | Yes — wrapped with `runAs()` |
| Application-created asynchronous work | Application schedules its own task | Only if submitted from a wrapped invocation **and** executed on a WildFly-managed executor (EE Concurrency `ManagedExecutorService` captures the current identity at submission). On application-managed threads the application must propagate the identity itself |
| Return from each invocation/callback | Thread becomes available for other work | `runAs()` restores the previous identity |

The identity is transferred by a one-time token in the internal request metadata, not by
a thread-local, so the bridge works regardless of which thread gRPC uses for `startCall`
and listener callbacks.

---

## Reading the Security Identity

The security bridge is internal to the subsystem. Applications should use Jakarta security
semantics on CDI beans, such as `@RolesAllowed`; the subsystem does not expose a gRPC
`Context` key or other identity API to service implementations or server interceptors.

---

## `@RolesAllowed` on CDI Beans

`@RolesAllowed` works transparently on CDI beans injected into gRPC services.
No extra annotation is required:

```java
import jakarta.annotation.security.RolesAllowed;
import jakarta.enterprise.context.ApplicationScoped;

@ApplicationScoped
public class OrderService {

    @RolesAllowed("admin")
    public void placeOrder(Order order) {
        // Only reachable when the caller has the "admin" role
    }
}
```

```java
@Dependent
public class OrderGrpcService extends OrderServiceGrpc.OrderServiceImplBase {

    @Inject
    OrderService orderService;

    @Override
    public void placeOrder(PlaceOrderRequest request, StreamObserver<PlaceOrderResponse> observer) {
        try {
            orderService.placeOrder(toOrder(request));
            observer.onNext(PlaceOrderResponse.getDefaultInstance());
            observer.onCompleted();
        } catch (SecurityException e) {
            observer.onError(Status.PERMISSION_DENIED.withDescription(e.getMessage()).asRuntimeException());
        }
    }
}
```

### How it works

The gRPC subsystem registers an internal CDI Portable Extension through WildFly's Weld
capability for CDI-enabled gRPC deployments:

- **`BeforeBeanDiscovery`**: registers `GrpcRolesAllowedInterceptor` so CDI discovers it
  from the subsystem module (not the deployment archive)
- **`ProcessAnnotatedType`**: adds the internal `@GrpcSecuredBinding` interceptor binding to
  any CDI bean class that has `@RolesAllowed` on its methods — invisibly, without user action
- **`GrpcRolesAllowedInterceptor`**: fires for beans bound with `@GrpcSecuredBinding` and
  checks `@RolesAllowed` values against `SecurityDomain.getCurrent().getCurrentSecurityIdentity()`,
  throwing `SecurityException` when access is denied

The extension remains loaded by the subsystem module; it is not visible to the deployment.

### Role configuration

Roles come from the `groups` attribute in the Elytron realm, mapped via `simple-role-decoder`:

```
/subsystem=elytron/simple-role-decoder=grpc-role-decoder:add(attribute=groups)
/subsystem=elytron/security-domain=grpc-domain:add(
    ...
    realms=[{realm=grpc-realm, role-decoder=grpc-role-decoder}],
    ...)
```

Then assign roles to users:

```
/subsystem=elytron/filesystem-realm=grpc-realm:add-identity-attribute(
    identity=alice, name=groups, value=[admin, grpc-user])
```

---

## Mutual TLS Client Certificate Authentication

When mutual TLS is configured on the Undertow HTTPS listener and the WAR has a security
domain configured via `jboss-web.xml`:

1. Undertow validates the client certificate at the TLS layer (`need-client-auth=true`
   on the HTTPS listener)
2. Undertow's `CLIENT_CERT` HTTP authentication mechanism maps the certificate principal to
   the Elytron security domain
3. The servlet filter transfers the resulting `SecurityIdentity` to the gRPC call with a
   one-time internal metadata token
4. `ElytronSecurityIdentityInterceptor` claims that token and wraps callbacks with `runAs()`

The Elytron security domain should use an `x500-attribute-principal-decoder` to extract
the relevant field (e.g., `CN`) from the certificate subject:

```
/subsystem=elytron/x500-attribute-principal-decoder=grpc-cn-decoder:add(attribute-name=CN)
/subsystem=elytron/security-domain=grpc-mtls-domain:add(
    default-realm=grpc-mtls-realm,
    principal-decoder=grpc-cn-decoder,
    realms=[{realm=grpc-mtls-realm}],
    permission-mapper=default-permission-mapper)
```

The realm must have an identity whose name matches the decoded principal (e.g., an identity
named `"client"` for a certificate with `CN=client`).

The client certificate's CN generated by the `ssl-gen` module is `client`.

Mutual TLS authentication also works under constraint-driven authentication
(`<proactive-authentication>false</proactive-authentication>` in `jboss-web.xml`):
the servlet filter detects TLS client certificates as authentication evidence and
triggers the `CLIENT_CERT` mechanism for them.

---

## Summary

| Authentication mechanism | Configuration required | Identity source in service |
|---|---|---|
| HTTP BASIC (plaintext) | `jboss-web.xml` security domain + `application-security-domain` with `http-authentication-factory` | CDI authorization such as `@RolesAllowed` |
| Mutual TLS | `jboss-web.xml` security domain + `application-security-domain` with `security-domain` + `need-client-auth` on HTTPS listener | CDI authorization such as `@RolesAllowed` |
| None (unauthenticated) | No security domain in `jboss-web.xml` | CDI authorization denies protected operations |

All mechanisms make `@RolesAllowed` work on `@Inject`-ed CDI beans without any extra
annotation on the CDI bean or the gRPC service implementation.

All mechanisms work under both proactive authentication (the WildFly default) and
constraint-driven authentication (`<proactive-authentication>false</proactive-authentication>`
in `jboss-web.xml`): in the latter case, the servlet filter authenticates gRPC requests
that carry credentials itself, and anonymous callers are never challenged — they reach
the service, where application-level authorization (e.g. `@RolesAllowed`) denies access
to protected operations.
