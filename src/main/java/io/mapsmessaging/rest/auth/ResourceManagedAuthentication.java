package io.mapsmessaging.rest.auth;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * The annotated REST resource method authenticates every request itself.
 * Only trusted server-side extensions may use this instead of Maps session authentication.
 * The method must fail closed before accessing protected data, even when Maps authentication is disabled.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface ResourceManagedAuthentication {
}
