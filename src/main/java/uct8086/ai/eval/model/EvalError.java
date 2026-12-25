package uct8086.ai.eval.model;

/** Domain exceptions mapped to 400/404/409 by the global exception handler. */
public final class EvalError {

    private EvalError() {
    }

    public static class NotFound extends RuntimeException {
        public NotFound(String message) {
            super(message);
        }
    }

    public static class Validation extends RuntimeException {
        public Validation(String message) {
            super(message);
        }
    }

    public static class Conflict extends RuntimeException {
        public Conflict(String message) {
            super(message);
        }
    }

    /** Evaluator is authenticated but not allowed to use the evaluation subsystem. */
    public static class Forbidden extends RuntimeException {
        public Forbidden(String message) {
            super(message);
        }
    }
}
