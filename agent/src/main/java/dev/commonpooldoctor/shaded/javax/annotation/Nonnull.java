package dev.commonpooldoctor.shaded.javax.annotation;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Stub interno da anotação compile-only javax.annotation.Nonnull usada pelo
 * Byte Buddy. Fica no pacote relocado do shaded jar (nunca em javax.annotation
 * no classpath do app). Serve só para o parser de anotações resolver o tipo.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({
        ElementType.METHOD,
        ElementType.FIELD,
        ElementType.PARAMETER,
        ElementType.LOCAL_VARIABLE,
        ElementType.TYPE_USE,
        ElementType.TYPE,
        ElementType.CONSTRUCTOR,
        ElementType.ANNOTATION_TYPE,
        ElementType.PACKAGE
})
public @interface Nonnull {
}
