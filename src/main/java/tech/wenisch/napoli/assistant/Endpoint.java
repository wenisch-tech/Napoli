package tech.wenisch.napoli.assistant;

/**
 * Where the model is.
 *
 * @param apiKey empty when the endpoint needs none
 */
public record Endpoint(String baseUrl, String model, String apiKey) {

    /** Keeps the key out of logs and error messages. */
    @Override
    public String toString() {
        return "Endpoint[" + baseUrl + ", " + model + "]";
    }
}
