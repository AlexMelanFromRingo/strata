package org.alex_melan.strata.plugin;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;

/** Loads the Paper adapter that {@link PaperVersionGate} chose, by class name. */
final class AdapterLoader {

    /** The adapter cannot be loaded; the message says why, for the server log. */
    static final class AdapterLoadException extends Exception {
        private static final long serialVersionUID = 1L;

        AdapterLoadException(String message, Throwable cause) {
            super(message, cause);
        }

        AdapterLoadException(String message) {
            super(message);
        }
    }

    private AdapterLoader() {}

    /**
     * {@code Class.forName(className)}, its public no-argument constructor, cast to {@link PaperAdapter}.
     *
     * @throws AdapterLoadException if the class is missing, is not a {@code PaperAdapter}, or cannot be constructed
     */
    static PaperAdapter load(String className, ClassLoader loader) throws AdapterLoadException {
        Class<?> type;
        try {
            type = Class.forName(className, true, loader);
        } catch (ClassNotFoundException | LinkageError e) {
            throw new AdapterLoadException("Paper adapter " + className + " not found in the Strata jar ("
                    + Quarantine.message(e) + "); the jar is incomplete or damaged, reinstall Strata", e);
        }
        if (!PaperAdapter.class.isAssignableFrom(type)) {
            throw new AdapterLoadException(className + " is not a " + PaperAdapter.class.getName());
        }
        try {
            Constructor<?> constructor = type.getConstructor();
            return (PaperAdapter) constructor.newInstance();
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            throw new AdapterLoadException("Paper adapter " + className + " failed to start: "
                    + Quarantine.message(cause), cause);
        } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
            throw new AdapterLoadException("Paper adapter " + className + " cannot be created: "
                    + Quarantine.message(e), e);
        }
    }
}
