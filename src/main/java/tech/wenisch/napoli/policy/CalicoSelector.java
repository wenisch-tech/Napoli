package tech.wenisch.napoli.policy;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Calico's selector language, such as {@code app == 'web' && !has(internal)}. */
final class CalicoSelector {

    private static final Pattern TOKEN = Pattern.compile(
            "\\s*(&&|\\|\\||==|!=|!|\\(|\\)|\\{|\\}|,|'[^']*'|\"[^\"]*\"|[A-Za-z0-9_./-]+)");

    private final List<String> tokens;
    private int position;

    private CalicoSelector(List<String> tokens) {
        this.tokens = tokens;
    }

    /** Returns null when the expression is not understood. An empty expression selects everything. */
    static Predicate<Map<String, String>> parse(String expression) {
        if (expression == null || expression.isBlank()) {
            return labels -> true;
        }
        List<String> tokens = new ArrayList<>();
        Matcher matcher = TOKEN.matcher(expression);
        int end = 0;
        while (matcher.find() && matcher.start() == end) {
            tokens.add(matcher.group(1));
            end = matcher.end();
        }
        if (!expression.substring(end).isBlank()) {
            return null;
        }
        try {
            CalicoSelector parser = new CalicoSelector(tokens);
            Predicate<Map<String, String>> result = parser.or();
            return parser.position == tokens.size() ? result : null;
        } catch (IllegalArgumentException | IndexOutOfBoundsException e) {
            return null;
        }
    }

    private Predicate<Map<String, String>> or() {
        Predicate<Map<String, String>> result = and();
        while (accept("||")) {
            result = result.or(and());
        }
        return result;
    }

    private Predicate<Map<String, String>> and() {
        Predicate<Map<String, String>> result = unary();
        while (accept("&&")) {
            result = result.and(unary());
        }
        return result;
    }

    private Predicate<Map<String, String>> unary() {
        if (accept("!")) {
            return unary().negate();
        }
        if (accept("(")) {
            Predicate<Map<String, String>> inner = or();
            expect(")");
            return inner;
        }
        String word = tokens.get(position++);
        if (word.equals("has") && accept("(")) {
            String key = tokens.get(position++);
            expect(")");
            return labels -> labels.containsKey(key);
        }
        if (word.equals("all") && accept("(")) {
            expect(")");
            return labels -> true;
        }
        if (word.equals("global") && accept("(")) {
            expect(")");
            return labels -> false;
        }
        return comparison(word);
    }

    private Predicate<Map<String, String>> comparison(String key) {
        String operator = tokens.get(position++);
        switch (operator) {
            case "==" -> {
                String value = string();
                return labels -> value.equals(labels.get(key));
            }
            case "!=" -> {
                String value = string();
                return labels -> !value.equals(labels.get(key));
            }
            case "contains" -> {
                String value = string();
                return labels -> labels.containsKey(key) && labels.get(key).contains(value);
            }
            case "starts", "ends" -> {
                expect("with");
                String value = string();
                return operator.equals("starts")
                        ? labels -> labels.containsKey(key) && labels.get(key).startsWith(value)
                        : labels -> labels.containsKey(key) && labels.get(key).endsWith(value);
            }
            case "in" -> {
                Set<String> values = set();
                return labels -> labels.containsKey(key) && values.contains(labels.get(key));
            }
            case "not" -> {
                expect("in");
                Set<String> values = set();
                return labels -> !labels.containsKey(key) || !values.contains(labels.get(key));
            }
            default -> throw new IllegalArgumentException("Unknown operator " + operator);
        }
    }

    private Set<String> set() {
        expect("{");
        Set<String> values = new HashSet<>();
        while (!accept("}")) {
            values.add(string());
            accept(",");
        }
        return values;
    }

    private String string() {
        String token = tokens.get(position++);
        if (token.length() < 2 || !(token.startsWith("'") || token.startsWith("\""))) {
            throw new IllegalArgumentException("Expected a quoted value");
        }
        return token.substring(1, token.length() - 1);
    }

    private boolean accept(String token) {
        if (position < tokens.size() && tokens.get(position).equals(token)) {
            position++;
            return true;
        }
        return false;
    }

    private void expect(String token) {
        if (!accept(token)) {
            throw new IllegalArgumentException("Expected " + token);
        }
    }
}
