package tech.wenisch.napoli.assistant;

/** Something about the model endpoint, said in words the person can act on. */
public class AssistantException extends RuntimeException {

    public AssistantException(String message) {
        super(message);
    }
}
