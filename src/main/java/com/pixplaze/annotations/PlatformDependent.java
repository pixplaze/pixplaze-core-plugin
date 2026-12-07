package com.pixplaze.annotations;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;


/**
 * This annotation warns that the code only works on the specified platform.
 * Code marked with this annotation is a temporary solution
 * and should be rewritten to be platform-independent.
 */
@Target({ElementType.TYPE, ElementType.FIELD, ElementType.METHOD, ElementType.PARAMETER})
@Retention(RetentionPolicy.SOURCE)
public @interface PlatformDependent {
    Platform value();
    enum Platform {
        BUKKIT,
        VELOCITY,
        SPONGE
    }
}
