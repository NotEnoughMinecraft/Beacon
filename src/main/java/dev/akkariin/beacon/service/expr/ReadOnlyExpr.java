/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.service.expr;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Pure, zero-reflection, zero-dependency, step-bounded expression parser and AST evaluator
 * for read-only client-side game predicates ({@code beacon/wait_until}).
 *
 * <p>Supports literals, arrays, objects, member/index navigation (null-safe), arithmetic,
 * comparison, short-circuit boolean logic, ternary expressions, and a fixed allowlist of
 * pure helper functions.</p>
 */
public final class ReadOnlyExpr {

    public static final int MAX_EXPR_LENGTH = 4096;
    public static final int MAX_DEPTH = 24;
    public static final int DEFAULT_MAX_STEPS = 2000;
    public static final int MAX_FUNC_ARGS = 16;

    public static final Set<String> SNAPSHOT_SECTIONS = Set.of(
            "player",
            "world",
            "blocks",
            "inventory",
            "screen",
            "chat",
            "packets",
            "performance",
            "safety"
    );

    public static final class ExprException extends IllegalArgumentException {
        public ExprException(String message) {
            super(message);
        }
    }

    public record EvalContext(
            JsonObject current,
            JsonObject baseline,
            long ticks,
            long elapsedMs,
            long startChatSeq,
            long startPacketSeq,
            Long startGameTime,
            int maxSteps
    ) {
        public EvalContext(
                JsonObject current,
                JsonObject baseline,
                long ticks,
                long elapsedMs,
                long startChatSeq,
                long startPacketSeq,
                Long startGameTime
        ) {
            this(current, baseline, ticks, elapsedMs, startChatSeq, startPacketSeq, startGameTime, DEFAULT_MAX_STEPS);
        }
    }

    private final String source;
    private final Node root;
    private final Set<String> referencedSections;

    private ReadOnlyExpr(String source, Node root, Set<String> referencedSections) {
        this.source = source;
        this.root = root;
        this.referencedSections = Collections.unmodifiableSet(referencedSections);
    }

    public static ReadOnlyExpr parse(String expression) {
        if (expression == null || expression.isBlank()) {
            throw new ExprException("Expression must be a non-empty string");
        }
        if (expression.length() > MAX_EXPR_LENGTH) {
            throw new ExprException("Expression exceeds maximum length of " + MAX_EXPR_LENGTH + " characters");
        }
        Lexer lexer = new Lexer(expression);
        List<Token> tokens = lexer.tokenize();
        Parser parser = new Parser(tokens);
        Node root = parser.parseExpression(0);
        parser.expect(TokenType.EOF, "Unexpected trailing token");

        Set<String> sections = new LinkedHashSet<>();
        collectSections(root, sections);
        return new ReadOnlyExpr(expression, root, sections);
    }

    public String source() {
        return source;
    }

    public Set<String> referencedSections() {
        return referencedSections;
    }

    public Object evaluate(EvalContext ctx) {
        Evaluator eval = new Evaluator(ctx, ctx.maxSteps() > 0 ? ctx.maxSteps() : DEFAULT_MAX_STEPS);
        return eval.eval(root);
    }

    public boolean evaluateBoolean(EvalContext ctx) {
        return isTruthy(evaluate(ctx));
    }

    public static JsonElement toJson(Object value) {
        if (value == null) {
            return JsonNull.INSTANCE;
        }
        if (value instanceof JsonElement je) {
            return je;
        }
        if (value instanceof Boolean b) {
            return new JsonPrimitive(b);
        }
        if (value instanceof Number n) {
            double d = n.doubleValue();
            if (!Double.isFinite(d)) {
                return JsonNull.INSTANCE;
            }
            if (d == Math.rint(d) && Math.abs(d) < 9.0e15) {
                return new JsonPrimitive((long) d);
            }
            return new JsonPrimitive(n);
        }
        if (value instanceof String s) {
            return new JsonPrimitive(s);
        }
        if (value instanceof List<?> list) {
            JsonArray arr = new JsonArray();
            for (Object item : list) {
                arr.add(toJson(item));
            }
            return arr;
        }
        if (value instanceof Map<?, ?> map) {
            JsonObject obj = new JsonObject();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                obj.add(String.valueOf(entry.getKey()), toJson(entry.getValue()));
            }
            return obj;
        }
        return new JsonPrimitive(String.valueOf(value));
    }

    public static boolean isTruthy(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof JsonNull) {
            return false;
        }
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof Number n) {
            double d = n.doubleValue();
            return d != 0.0 && !Double.isNaN(d);
        }
        if (value instanceof String s) {
            return !s.isEmpty();
        }
        if (value instanceof JsonPrimitive p) {
            if (p.isBoolean()) {
                return p.getAsBoolean();
            }
            if (p.isNumber()) {
                double d = p.getAsDouble();
                return d != 0.0 && !Double.isNaN(d);
            }
            return !p.getAsString().isEmpty();
        }
        return true;
    }

    // -------------------------------------------------------------------------
    // Dependency collection
    // -------------------------------------------------------------------------

    private static void collectSections(Node node, Set<String> out) {
        switch (node) {
            case LiteralNode ignored -> {
            }
            case IdentNode ident -> {
                if (SNAPSHOT_SECTIONS.contains(ident.name)) {
                    out.add(ident.name);
                }
            }
            case ArrayNode arr -> {
                for (Node el : arr.elements) {
                    collectSections(el, out);
                }
            }
            case ObjectNode obj -> {
                for (Node val : obj.entries.values()) {
                    collectSections(val, out);
                }
            }
            case UnaryNode u -> collectSections(u.operand, out);
            case BinaryNode b -> {
                collectSections(b.left, out);
                collectSections(b.right, out);
            }
            case TernaryNode t -> {
                collectSections(t.condition, out);
                collectSections(t.whenTrue, out);
                collectSections(t.whenFalse, out);
            }
            case MemberNode m -> collectSections(m.target, out);
            case IndexNode idx -> {
                collectSections(idx.target, out);
                collectSections(idx.index, out);
            }
            case CallNode call -> {
                for (Node arg : call.args) {
                    collectSections(arg, out);
                }
                switch (call.name) {
                    case "countItem", "hasItem" -> out.add("inventory");
                    case "hasEffect" -> out.add("player");
                    case "hasBlock" -> out.add("blocks");
                    case "hasEntity" -> out.add("world");
                    case "hasChat" -> out.add("chat");
                    case "hasPacket" -> out.add("packets");
                    case "changed", "delta" -> {
                        if (!call.args.isEmpty() && call.args.getFirst() instanceof LiteralNode lit
                                && lit.value instanceof String path) {
                            String rootSeg = extractRootSegment(path);
                            if (SNAPSHOT_SECTIONS.contains(rootSeg)) {
                                out.add(rootSeg);
                            }
                        } else {
                            out.add("player");
                            out.add("world");
                            out.add("inventory");
                            out.add("screen");
                        }
                    }
                    default -> {
                    }
                }
            }
        }
    }

    private static String extractRootSegment(String path) {
        if (path == null || path.isBlank()) {
            return "";
        }
        int dot = path.indexOf('.');
        int bracket = path.indexOf('[');
        int end = path.length();
        if (dot >= 0) {
            end = Math.min(end, dot);
        }
        if (bracket >= 0) {
            end = Math.min(end, bracket);
        }
        return path.substring(0, end).trim();
    }

    // -------------------------------------------------------------------------
    // Lexer
    // -------------------------------------------------------------------------

    private enum TokenType {
        NUMBER,
        STRING,
        IDENT,
        TRUE,
        FALSE,
        NULL,
        LPAREN,
        RPAREN,
        LBRACKET,
        RBRACKET,
        LBRACE,
        RBRACE,
        DOT,
        COMMA,
        COLON,
        QUESTION,
        PLUS,
        MINUS,
        STAR,
        SLASH,
        PERCENT,
        BANG,
        EQ,
        NEQ,
        LT,
        LTE,
        GT,
        GTE,
        AND,
        OR,
        EOF
    }

    private record Token(TokenType type, String text, Object value, int pos) {
    }

    private static final class Lexer {
        private final String input;
        private int pos = 0;

        Lexer(String input) {
            this.input = input;
        }

        List<Token> tokenize() {
            List<Token> tokens = new ArrayList<>();
            while (pos < input.length()) {
                char c = input.charAt(pos);
                if (Character.isWhitespace(c)) {
                    pos++;
                    continue;
                }
                int start = pos;
                switch (c) {
                    case '(' -> {
                        tokens.add(new Token(TokenType.LPAREN, "(", null, start));
                        pos++;
                    }
                    case ')' -> {
                        tokens.add(new Token(TokenType.RPAREN, ")", null, start));
                        pos++;
                    }
                    case '[' -> {
                        tokens.add(new Token(TokenType.LBRACKET, "[", null, start));
                        pos++;
                    }
                    case ']' -> {
                        tokens.add(new Token(TokenType.RBRACKET, "]", null, start));
                        pos++;
                    }
                    case '{' -> {
                        tokens.add(new Token(TokenType.LBRACE, "{", null, start));
                        pos++;
                    }
                    case '}' -> {
                        tokens.add(new Token(TokenType.RBRACE, "}", null, start));
                        pos++;
                    }
                    case '.' -> {
                        tokens.add(new Token(TokenType.DOT, ".", null, start));
                        pos++;
                    }
                    case ',' -> {
                        tokens.add(new Token(TokenType.COMMA, ",", null, start));
                        pos++;
                    }
                    case ':' -> {
                        tokens.add(new Token(TokenType.COLON, ":", null, start));
                        pos++;
                    }
                    case '?' -> {
                        tokens.add(new Token(TokenType.QUESTION, "?", null, start));
                        pos++;
                    }
                    case '+' -> {
                        tokens.add(new Token(TokenType.PLUS, "+", null, start));
                        pos++;
                    }
                    case '-' -> {
                        tokens.add(new Token(TokenType.MINUS, "-", null, start));
                        pos++;
                    }
                    case '*' -> {
                        tokens.add(new Token(TokenType.STAR, "*", null, start));
                        pos++;
                    }
                    case '/' -> {
                        tokens.add(new Token(TokenType.SLASH, "/", null, start));
                        pos++;
                    }
                    case '%' -> {
                        tokens.add(new Token(TokenType.PERCENT, "%", null, start));
                        pos++;
                    }
                    case '!' -> {
                        if (match('=')) {
                            if (match('=')) {
                                tokens.add(new Token(TokenType.NEQ, "!==", null, start));
                            } else {
                                tokens.add(new Token(TokenType.NEQ, "!=", null, start));
                            }
                        } else {
                            tokens.add(new Token(TokenType.BANG, "!", null, start));
                            pos++;
                        }
                    }
                    case '=' -> {
                        if (match('=')) {
                            if (match('=')) {
                                tokens.add(new Token(TokenType.EQ, "===", null, start));
                            } else {
                                tokens.add(new Token(TokenType.EQ, "==", null, start));
                            }
                        } else {
                            throw new ExprException("Unexpected '=' at position " + start + " (use '==' for equality)");
                        }
                    }
                    case '<' -> {
                        if (match('=')) {
                            tokens.add(new Token(TokenType.LTE, "<=", null, start));
                        } else {
                            tokens.add(new Token(TokenType.LT, "<", null, start));
                            pos++;
                        }
                    }
                    case '>' -> {
                        if (match('=')) {
                            tokens.add(new Token(TokenType.GTE, ">=", null, start));
                        } else {
                            tokens.add(new Token(TokenType.GT, ">", null, start));
                            pos++;
                        }
                    }
                    case '&' -> {
                        if (match('&')) {
                            tokens.add(new Token(TokenType.AND, "&&", null, start));
                        } else {
                            throw new ExprException("Unexpected '&' at position " + start + " (use '&&')");
                        }
                    }
                    case '|' -> {
                        if (match('|')) {
                            tokens.add(new Token(TokenType.OR, "||", null, start));
                        } else {
                            throw new ExprException("Unexpected '|' at position " + start + " (use '||')");
                        }
                    }
                    case '\'', '"' -> tokens.add(readString(c));
                    default -> {
                        if (Character.isDigit(c)) {
                            tokens.add(readNumber());
                        } else if (isIdentStart(c)) {
                            tokens.add(readIdent());
                        } else {
                            throw new ExprException("Unexpected character '" + c + "' at position " + start);
                        }
                    }
                }
            }
            tokens.add(new Token(TokenType.EOF, "", null, pos));
            return tokens;
        }

        private boolean match(char expectedNext) {
            if (pos + 1 < input.length() && input.charAt(pos + 1) == expectedNext) {
                pos += 2;
                return true;
            }
            return false;
        }

        private Token readString(char quote) {
            int start = pos++;
            StringBuilder sb = new StringBuilder();
            while (pos < input.length()) {
                char c = input.charAt(pos++);
                if (c == quote) {
                    return new Token(TokenType.STRING, sb.toString(), sb.toString(), start);
                }
                if (c == '\\') {
                    if (pos >= input.length()) {
                        throw new ExprException("Unterminated escape sequence in string at position " + start);
                    }
                    char esc = input.charAt(pos++);
                    switch (esc) {
                        case '\\' -> sb.append('\\');
                        case '\'' -> sb.append('\'');
                        case '"' -> sb.append('"');
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        default -> throw new ExprException("Invalid escape '\\" + esc + "' at position " + (pos - 1));
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new ExprException("Unterminated string literal starting at position " + start);
        }

        private Token readNumber() {
            int start = pos;
            while (pos < input.length() && Character.isDigit(input.charAt(pos))) {
                pos++;
            }
            if (pos < input.length() && input.charAt(pos) == '.'
                    && pos + 1 < input.length() && Character.isDigit(input.charAt(pos + 1))) {
                pos++;
                while (pos < input.length() && Character.isDigit(input.charAt(pos))) {
                    pos++;
                }
            }
            if (pos < input.length() && (input.charAt(pos) == 'e' || input.charAt(pos) == 'E')) {
                pos++;
                if (pos < input.length() && (input.charAt(pos) == '+' || input.charAt(pos) == '-')) {
                    pos++;
                }
                int expStart = pos;
                while (pos < input.length() && Character.isDigit(input.charAt(pos))) {
                    pos++;
                }
                if (pos == expStart) {
                    throw new ExprException("Invalid exponent in number literal at position " + start);
                }
            }
            String text = input.substring(start, pos);
            double value;
            try {
                value = Double.parseDouble(text);
            } catch (NumberFormatException e) {
                throw new ExprException("Invalid number literal '" + text + "' at position " + start);
            }
            return new Token(TokenType.NUMBER, text, value, start);
        }

        private Token readIdent() {
            int start = pos++;
            while (pos < input.length() && isIdentPart(input.charAt(pos))) {
                pos++;
            }
            String text = input.substring(start, pos);
            return switch (text) {
                case "true" -> new Token(TokenType.TRUE, text, Boolean.TRUE, start);
                case "false" -> new Token(TokenType.FALSE, text, Boolean.FALSE, start);
                case "null" -> new Token(TokenType.NULL, text, null, start);
                default -> new Token(TokenType.IDENT, text, text, start);
            };
        }

        private static boolean isIdentStart(char c) {
            return Character.isLetter(c) || c == '_' || c == '$';
        }

        private static boolean isIdentPart(char c) {
            return Character.isLetterOrDigit(c) || c == '_' || c == '$';
        }
    }

    // -------------------------------------------------------------------------
    // AST Nodes
    // -------------------------------------------------------------------------

    private sealed interface Node permits
            LiteralNode,
            IdentNode,
            ArrayNode,
            ObjectNode,
            UnaryNode,
            BinaryNode,
            TernaryNode,
            MemberNode,
            IndexNode,
            CallNode {
    }

    private record LiteralNode(Object value) implements Node {
    }

    private record IdentNode(String name) implements Node {
    }

    private record ArrayNode(List<Node> elements) implements Node {
    }

    private record ObjectNode(Map<String, Node> entries) implements Node {
    }

    private record UnaryNode(TokenType op, Node operand) implements Node {
    }

    private record BinaryNode(TokenType op, Node left, Node right) implements Node {
    }

    private record TernaryNode(Node condition, Node whenTrue, Node whenFalse) implements Node {
    }

    private record MemberNode(Node target, String property) implements Node {
    }

    private record IndexNode(Node target, Node index) implements Node {
    }

    private record CallNode(String name, List<Node> args) implements Node {
    }

    // -------------------------------------------------------------------------
    // Parser
    // -------------------------------------------------------------------------

    private static final class Parser {
        private final List<Token> tokens;
        private int pos = 0;

        Parser(List<Token> tokens) {
            this.tokens = tokens;
        }

        private Token peek() {
            return tokens.get(pos);
        }

        private Token advance() {
            Token t = tokens.get(pos);
            if (pos < tokens.size() - 1) {
                pos++;
            }
            return t;
        }

        private boolean match(TokenType type) {
            if (peek().type == type) {
                advance();
                return true;
            }
            return false;
        }

        private Token expect(TokenType type, String msg) {
            Token t = peek();
            if (t.type != type) {
                throw new ExprException(msg + " at position " + t.pos + " (got '" + t.text + "')");
            }
            return advance();
        }

        private static void checkDepth(int depth) {
            if (depth > MAX_DEPTH) {
                throw new ExprException("Expression nesting depth exceeds maximum of " + MAX_DEPTH);
            }
        }

        Node parseExpression(int depth) {
            checkDepth(depth);
            return parseTernary(depth);
        }

        private Node parseTernary(int depth) {
            checkDepth(depth);
            Node expr = parseOr(depth);
            if (match(TokenType.QUESTION)) {
                Node whenTrue = parseExpression(depth + 1);
                expect(TokenType.COLON, "Expected ':' in ternary expression");
                Node whenFalse = parseExpression(depth + 1);
                return new TernaryNode(expr, whenTrue, whenFalse);
            }
            return expr;
        }

        private Node parseOr(int depth) {
            Node left = parseAnd(depth);
            while (match(TokenType.OR)) {
                left = new BinaryNode(TokenType.OR, left, parseAnd(depth));
            }
            return left;
        }

        private Node parseAnd(int depth) {
            Node left = parseEquality(depth);
            while (match(TokenType.AND)) {
                left = new BinaryNode(TokenType.AND, left, parseEquality(depth));
            }
            return left;
        }

        private Node parseEquality(int depth) {
            Node left = parseComparison(depth);
            while (peek().type == TokenType.EQ || peek().type == TokenType.NEQ) {
                TokenType op = advance().type;
                left = new BinaryNode(op, left, parseComparison(depth));
            }
            return left;
        }

        private Node parseComparison(int depth) {
            Node left = parseAdditive(depth);
            while (peek().type == TokenType.LT || peek().type == TokenType.LTE
                    || peek().type == TokenType.GT || peek().type == TokenType.GTE) {
                TokenType op = advance().type;
                left = new BinaryNode(op, left, parseAdditive(depth));
            }
            return left;
        }

        private Node parseAdditive(int depth) {
            Node left = parseMultiplicative(depth);
            while (peek().type == TokenType.PLUS || peek().type == TokenType.MINUS) {
                TokenType op = advance().type;
                left = new BinaryNode(op, left, parseMultiplicative(depth));
            }
            return left;
        }

        private Node parseMultiplicative(int depth) {
            Node left = parseUnary(depth);
            while (peek().type == TokenType.STAR || peek().type == TokenType.SLASH || peek().type == TokenType.PERCENT) {
                TokenType op = advance().type;
                left = new BinaryNode(op, left, parseUnary(depth));
            }
            return left;
        }

        private Node parseUnary(int depth) {
            checkDepth(depth);
            if (peek().type == TokenType.BANG || peek().type == TokenType.MINUS || peek().type == TokenType.PLUS) {
                TokenType op = advance().type;
                return new UnaryNode(op, parseUnary(depth + 1));
            }
            return parsePostfix(depth);
        }

        private Node parsePostfix(int depth) {
            Node node = parsePrimary(depth);
            while (true) {
                if (match(TokenType.DOT)) {
                    Token prop = expect(TokenType.IDENT, "Expected property name after '.'");
                    node = new MemberNode(node, prop.text);
                } else if (match(TokenType.LBRACKET)) {
                    Node index = parseExpression(depth + 1);
                    expect(TokenType.RBRACKET, "Expected ']' after index expression");
                    node = new IndexNode(node, index);
                } else {
                    break;
                }
            }
            return node;
        }

        private Node parsePrimary(int depth) {
            checkDepth(depth);
            Token t = peek();
            switch (t.type) {
                case NUMBER, STRING, TRUE, FALSE, NULL -> {
                    advance();
                    return new LiteralNode(t.value);
                }
                case IDENT -> {
                    advance();
                    if (match(TokenType.LPAREN)) {
                        List<Node> args = new ArrayList<>();
                        if (!match(TokenType.RPAREN)) {
                            do {
                                if (args.size() >= MAX_FUNC_ARGS) {
                                    throw new ExprException("Function '" + t.text + "' exceeds max " + MAX_FUNC_ARGS + " arguments");
                                }
                                args.add(parseExpression(depth + 1));
                            } while (match(TokenType.COMMA));
                            expect(TokenType.RPAREN, "Expected ')' after function arguments");
                        }
                        if (!SUPPORTED_FUNCTIONS.contains(t.text)) {
                            throw new ExprException("Unknown function '" + t.text + "'");
                        }
                        return new CallNode(t.text, args);
                    }
                    return new IdentNode(t.text);
                }
                case LPAREN -> {
                    advance();
                    Node inner = parseExpression(depth + 1);
                    expect(TokenType.RPAREN, "Expected ')'");
                    return inner;
                }
                case LBRACKET -> {
                    advance();
                    List<Node> elements = new ArrayList<>();
                    if (!match(TokenType.RBRACKET)) {
                        do {
                            elements.add(parseExpression(depth + 1));
                        } while (match(TokenType.COMMA));
                        expect(TokenType.RBRACKET, "Expected ']'");
                    }
                    return new ArrayNode(elements);
                }
                case LBRACE -> {
                    advance();
                    Map<String, Node> entries = new LinkedHashMap<>();
                    if (!match(TokenType.RBRACE)) {
                        do {
                            Token keyTok = peek();
                            String key;
                            if (keyTok.type == TokenType.IDENT || keyTok.type == TokenType.STRING) {
                                advance();
                                key = keyTok.text;
                            } else {
                                throw new ExprException("Expected object key at position " + keyTok.pos);
                            }
                            expect(TokenType.COLON, "Expected ':' after object key");
                            entries.put(key, parseExpression(depth + 1));
                        } while (match(TokenType.COMMA));
                        expect(TokenType.RBRACE, "Expected '}'");
                    }
                    return new ObjectNode(entries);
                }
                default -> throw new ExprException("Unexpected token '" + t.text + "' at position " + t.pos);
            }
        }
    }

    private static final Set<String> SUPPORTED_FUNCTIONS = Set.of(
            "abs", "min", "max", "floor", "ceil", "round", "sqrt", "clamp",
            "dist", "distXZ",
            "len", "contains", "startsWith", "endsWith", "lower", "upper",
            "countItem", "hasItem", "hasEffect", "hasBlock", "hasEntity", "hasChat", "hasPacket",
            "changed", "delta"
    );

    // -------------------------------------------------------------------------
    // Evaluator
    // -------------------------------------------------------------------------

    private static final class Evaluator {
        private final EvalContext ctx;
        private final int maxSteps;
        private int steps = 0;

        Evaluator(EvalContext ctx, int maxSteps) {
            this.ctx = ctx;
            this.maxSteps = maxSteps;
        }

        private void tickStep() {
            if (++steps > maxSteps) {
                throw new ExprException("Expression evaluation exceeded step limit of " + maxSteps);
            }
        }

        Object eval(Node node) {
            tickStep();
            return switch (node) {
                case LiteralNode lit -> lit.value;
                case IdentNode ident -> resolveIdent(ident.name);
                case ArrayNode arr -> {
                    List<Object> out = new ArrayList<>(arr.elements.size());
                    for (Node el : arr.elements) {
                        out.add(eval(el));
                    }
                    yield out;
                }
                case ObjectNode obj -> {
                    Map<String, Object> out = new LinkedHashMap<>();
                    for (Map.Entry<String, Node> e : obj.entries.entrySet()) {
                        out.put(e.getKey(), eval(e.getValue()));
                    }
                    yield out;
                }
                case UnaryNode u -> {
                    Object v = eval(u.operand);
                    yield switch (u.op) {
                        case BANG -> !isTruthy(v);
                        case MINUS -> -toDouble(v);
                        case PLUS -> toDouble(v);
                        default -> throw new ExprException("Unsupported unary op: " + u.op);
                    };
                }
                case BinaryNode b -> evalBinary(b);
                case TernaryNode t -> isTruthy(eval(t.condition)) ? eval(t.whenTrue) : eval(t.whenFalse);
                case MemberNode m -> accessProperty(eval(m.target), m.property);
                case IndexNode idx -> accessIndex(eval(idx.target), eval(idx.index));
                case CallNode call -> evalCall(call);
            };
        }

        private Object resolveIdent(String name) {
            return switch (name) {
                case "ticks" -> (double) ctx.ticks;
                case "elapsedMs" -> (double) ctx.elapsedMs;
                case "startChatSeq" -> (double) ctx.startChatSeq;
                case "startPacketSeq" -> (double) ctx.startPacketSeq;
                case "startGameTime" -> ctx.startGameTime != null ? ctx.startGameTime.doubleValue() : null;
                default -> {
                    if (ctx.current != null && ctx.current.has(name)) {
                        yield unwrapJson(ctx.current.get(name));
                    }
                    yield null;
                }
            };
        }

        private Object evalBinary(BinaryNode b) {
            if (b.op == TokenType.AND) {
                Object left = eval(b.left);
                return isTruthy(left) ? eval(b.right) : left;
            }
            if (b.op == TokenType.OR) {
                Object left = eval(b.left);
                return isTruthy(left) ? left : eval(b.right);
            }
            Object left = eval(b.left);
            Object right = eval(b.right);
            return switch (b.op) {
                case EQ -> valuesEqual(left, right);
                case NEQ -> !valuesEqual(left, right);
                case LT -> compareNumbers(left, right) < 0;
                case LTE -> compareNumbers(left, right) <= 0;
                case GT -> compareNumbers(left, right) > 0;
                case GTE -> compareNumbers(left, right) >= 0;
                case PLUS -> {
                    if (left instanceof String || right instanceof String) {
                        yield stringify(left) + stringify(right);
                    }
                    yield toDouble(left) + toDouble(right);
                }
                case MINUS -> toDouble(left) - toDouble(right);
                case STAR -> toDouble(left) * toDouble(right);
                case SLASH -> {
                    double denom = toDouble(right);
                    yield denom == 0.0 ? Double.NaN : toDouble(left) / denom;
                }
                case PERCENT -> {
                    double denom = toDouble(right);
                    yield denom == 0.0 ? Double.NaN : toDouble(left) % denom;
                }
                default -> throw new ExprException("Unsupported binary op: " + b.op);
            };
        }

        private Object evalCall(CallNode call) {
            List<Object> args = new ArrayList<>(call.args.size());
            for (Node a : call.args) {
                args.add(eval(a));
            }
            return switch (call.name) {
                case "abs" -> {
                    requireArgs(call.name, args, 1, 1);
                    yield Math.abs(toDouble(args.getFirst()));
                }
                case "sqrt" -> {
                    requireArgs(call.name, args, 1, 1);
                    yield Math.sqrt(toDouble(args.getFirst()));
                }
                case "floor" -> {
                    requireArgs(call.name, args, 1, 1);
                    yield Math.floor(toDouble(args.getFirst()));
                }
                case "ceil" -> {
                    requireArgs(call.name, args, 1, 1);
                    yield Math.ceil(toDouble(args.getFirst()));
                }
                case "round" -> {
                    requireArgs(call.name, args, 1, 1);
                    double d = toDouble(args.getFirst());
                    yield Double.isFinite(d) ? (double) Math.round(d) : d;
                }
                case "clamp" -> {
                    requireArgs(call.name, args, 3, 3);
                    double v = toDouble(args.get(0));
                    double lo = toDouble(args.get(1));
                    double hi = toDouble(args.get(2));
                    yield Math.max(lo, Math.min(hi, v));
                }
                case "min" -> {
                    requireArgs(call.name, args, 1, MAX_FUNC_ARGS);
                    double best = Double.POSITIVE_INFINITY;
                    for (Object a : args) {
                        best = Math.min(best, toDouble(a));
                    }
                    yield best;
                }
                case "max" -> {
                    requireArgs(call.name, args, 1, MAX_FUNC_ARGS);
                    double best = Double.NEGATIVE_INFINITY;
                    for (Object a : args) {
                        best = Math.max(best, toDouble(a));
                    }
                    yield best;
                }
                case "dist" -> {
                    requireArgs(call.name, args, 2, 2);
                    double[] a = toVec3(args.get(0));
                    double[] b = toVec3(args.get(1));
                    if (a == null || b == null) {
                        yield Double.NaN;
                    }
                    double dx = a[0] - b[0];
                    double dy = a[1] - b[1];
                    double dz = a[2] - b[2];
                    yield Math.sqrt(dx * dx + dy * dy + dz * dz);
                }
                case "distXZ" -> {
                    requireArgs(call.name, args, 2, 2);
                    double[] a = toVec3(args.get(0));
                    double[] b = toVec3(args.get(1));
                    if (a == null || b == null) {
                        yield Double.NaN;
                    }
                    double dx = a[0] - b[0];
                    double dz = a[2] - b[2];
                    yield Math.sqrt(dx * dx + dz * dz);
                }
                case "len" -> {
                    requireArgs(call.name, args, 1, 1);
                    Object v = args.getFirst();
                    if (v == null) yield 0.0;
                    if (v instanceof String s) yield (double) s.length();
                    if (v instanceof List<?> list) yield (double) list.size();
                    if (v instanceof Map<?, ?> map) yield (double) map.size();
                    if (v instanceof JsonArray arr) yield (double) arr.size();
                    if (v instanceof JsonObject obj) yield (double) obj.size();
                    yield 0.0;
                }
                case "contains" -> {
                    requireArgs(call.name, args, 2, 2);
                    yield evalContains(args.get(0), args.get(1));
                }
                case "startsWith" -> {
                    requireArgs(call.name, args, 2, 2);
                    yield args.get(0) != null && args.get(1) != null
                            && stringify(args.get(0)).startsWith(stringify(args.get(1)));
                }
                case "endsWith" -> {
                    requireArgs(call.name, args, 2, 2);
                    yield args.get(0) != null && args.get(1) != null
                            && stringify(args.get(0)).endsWith(stringify(args.get(1)));
                }
                case "lower" -> {
                    requireArgs(call.name, args, 1, 1);
                    yield args.getFirst() == null ? "" : stringify(args.getFirst()).toLowerCase(Locale.ROOT);
                }
                case "upper" -> {
                    requireArgs(call.name, args, 1, 1);
                    yield args.getFirst() == null ? "" : stringify(args.getFirst()).toUpperCase(Locale.ROOT);
                }
                case "countItem" -> {
                    requireArgs(call.name, args, 1, 1);
                    yield (double) countItem(stringify(args.getFirst()));
                }
                case "hasItem" -> {
                    requireArgs(call.name, args, 1, 2);
                    int minCount = args.size() >= 2 ? (int) Math.ceil(toDouble(args.get(1))) : 1;
                    yield countItem(stringify(args.getFirst())) >= minCount;
                }
                case "hasEffect" -> {
                    requireArgs(call.name, args, 1, 1);
                    yield hasEffect(stringify(args.getFirst()));
                }
                case "hasBlock" -> {
                    requireArgs(call.name, args, 1, 1);
                    yield hasBlock(stringify(args.getFirst()));
                }
                case "hasEntity" -> {
                    requireArgs(call.name, args, 1, 2);
                    double maxDist = args.size() >= 2 ? toDouble(args.get(1)) : Double.POSITIVE_INFINITY;
                    yield hasEntity(stringify(args.getFirst()), maxDist);
                }
                case "hasChat" -> {
                    requireArgs(call.name, args, 1, 2);
                    long sinceSeq = args.size() >= 2 && args.get(1) != null
                            ? (long) toDouble(args.get(1))
                            : ctx.startChatSeq;
                    yield hasChat(stringify(args.getFirst()), sinceSeq);
                }
                case "hasPacket" -> {
                    requireArgs(call.name, args, 1, 3);
                    String dir = args.size() >= 2 && args.get(1) != null ? stringify(args.get(1)) : "ALL";
                    long sinceSeq = args.size() >= 3 && args.get(2) != null
                            ? (long) toDouble(args.get(2))
                            : ctx.startPacketSeq;
                    yield hasPacket(stringify(args.getFirst()), dir, sinceSeq);
                }
                case "changed" -> {
                    requireArgs(call.name, args, 1, 1);
                    String path = stringify(args.getFirst());
                    Object curVal = resolvePath(ctx.current, path);
                    Object baseVal = resolvePath(ctx.baseline, path);
                    yield !valuesEqual(curVal, baseVal);
                }
                case "delta" -> {
                    requireArgs(call.name, args, 1, 1);
                    String path = stringify(args.getFirst());
                    Object curVal = resolvePath(ctx.current, path);
                    Object baseVal = resolvePath(ctx.baseline, path);
                    double c = toDouble(curVal);
                    double b = toDouble(baseVal);
                    yield (Double.isNaN(c) || Double.isNaN(b)) ? Double.NaN : (c - b);
                }
                default -> throw new ExprException("Unknown function '" + call.name + "'");
            };
        }

        private boolean evalContains(Object haystack, Object needle) {
            if (haystack == null) {
                return false;
            }
            if (haystack instanceof String s) {
                return s.toLowerCase(Locale.ROOT).contains(stringify(needle).toLowerCase(Locale.ROOT));
            }
            if (haystack instanceof JsonArray arr) {
                for (JsonElement el : arr) {
                    if (valuesEqual(unwrapJson(el), needle)) {
                        return true;
                    }
                }
                return false;
            }
            if (haystack instanceof List<?> list) {
                for (Object el : list) {
                    if (valuesEqual(el, needle)) {
                        return true;
                    }
                }
                return false;
            }
            return false;
        }

        private int countItem(String rawId) {
            JsonObject inv = getObject(ctx.current, "inventory");
            if (inv == null || !inv.has("slots") || !inv.get("slots").isJsonArray()) {
                return 0;
            }
            String expected = normalizeId(rawId);
            int total = 0;
            for (JsonElement el : inv.getAsJsonArray("slots")) {
                if (!el.isJsonObject()) continue;
                JsonObject slot = el.getAsJsonObject();
                if (slot.has("empty") && slot.get("empty").isJsonPrimitive() && slot.get("empty").getAsBoolean()) {
                    continue;
                }
                String itemId = getString(slot, "itemId");
                if (itemId != null && itemId.equalsIgnoreCase(expected)) {
                    total += getInt(slot, "count", 0);
                }
            }
            return total;
        }

        private boolean hasEffect(String rawId) {
            JsonObject player = getObject(ctx.current, "player");
            if (player == null || !player.has("activeEffects") || !player.get("activeEffects").isJsonArray()) {
                return false;
            }
            String expected = normalizeId(rawId);
            for (JsonElement el : player.getAsJsonArray("activeEffects")) {
                if (!el.isJsonObject()) continue;
                String id = getString(el.getAsJsonObject(), "id");
                if (id != null && id.equalsIgnoreCase(expected)) {
                    return true;
                }
            }
            return false;
        }

        private boolean hasBlock(String rawId) {
            JsonObject blocks = getObject(ctx.current, "blocks");
            if (blocks == null || !blocks.has("blocks") || !blocks.get("blocks").isJsonArray()) {
                return false;
            }
            String expected = rawId.trim().toLowerCase(Locale.ROOT);
            for (JsonElement el : blocks.getAsJsonArray("blocks")) {
                if (!el.isJsonObject()) continue;
                String id = getString(el.getAsJsonObject(), "blockId");
                if (id != null) {
                    String lower = id.toLowerCase(Locale.ROOT);
                    if (lower.equals(expected) || (!expected.contains(":") && lower.equals("minecraft:" + expected))) {
                        return true;
                    }
                }
            }
            return false;
        }

        private boolean hasEntity(String typeSubstr, double maxDist) {
            JsonObject world = getObject(ctx.current, "world");
            if (world == null || !world.has("nearbyEntities") || !world.get("nearbyEntities").isJsonArray()) {
                return false;
            }
            String needle = typeSubstr.toLowerCase(Locale.ROOT);
            for (JsonElement el : world.getAsJsonArray("nearbyEntities")) {
                if (!el.isJsonObject()) continue;
                JsonObject e = el.getAsJsonObject();
                String type = getString(e, "type");
                String name = getString(e, "name");
                boolean matches = (type != null && type.toLowerCase(Locale.ROOT).contains(needle))
                        || (name != null && name.toLowerCase(Locale.ROOT).contains(needle));
                if (matches) {
                    double d = getDouble(e, "distance", 0.0);
                    if (d <= maxDist) {
                        return true;
                    }
                }
            }
            return false;
        }

        private boolean hasChat(String substr, long sinceSeq) {
            JsonObject chat = getObject(ctx.current, "chat");
            if (chat == null || !chat.has("messages") || !chat.get("messages").isJsonArray()) {
                return false;
            }
            String needle = substr.toLowerCase(Locale.ROOT);
            for (JsonElement el : chat.getAsJsonArray("messages")) {
                if (!el.isJsonObject()) continue;
                JsonObject msg = el.getAsJsonObject();
                long seq = getLong(msg, "seq", 0L);
                if (seq <= sinceSeq) continue;
                String text = getString(msg, "message");
                if (text != null && text.toLowerCase(Locale.ROOT).contains(needle)) {
                    return true;
                }
            }
            return false;
        }

        private boolean hasPacket(String substr, String direction, long sinceSeq) {
            JsonObject packets = getObject(ctx.current, "packets");
            if (packets == null || !packets.has("packets") || !packets.get("packets").isJsonArray()) {
                return false;
            }
            String needle = substr.toLowerCase(Locale.ROOT);
            String dirUpper = direction != null ? direction.trim().toUpperCase(Locale.ROOT) : "ALL";
            for (JsonElement el : packets.getAsJsonArray("packets")) {
                if (!el.isJsonObject()) continue;
                JsonObject pkt = el.getAsJsonObject();
                long seq = getLong(pkt, "seq", 0L);
                if (seq <= sinceSeq) continue;
                if (!"ALL".equals(dirUpper)) {
                    String pktDir = getString(pkt, "direction");
                    if (pktDir == null || !pktDir.equalsIgnoreCase(dirUpper)) continue;
                }
                String cls = getString(pkt, "packetClass");
                String sum = getString(pkt, "summary");
                if ((cls != null && cls.toLowerCase(Locale.ROOT).contains(needle))
                        || (sum != null && sum.toLowerCase(Locale.ROOT).contains(needle))) {
                    return true;
                }
            }
            return false;
        }

        private static Object resolvePath(JsonObject root, String path) {
            if (root == null || path == null || path.isBlank()) {
                return null;
            }
            Object cur = root;
            int i = 0;
            int len = path.length();
            while (i < len && cur != null) {
                char c = path.charAt(i);
                if (c == '.') {
                    i++;
                    continue;
                }
                if (c == '[') {
                    int close = path.indexOf(']', i + 1);
                    if (close < 0) {
                        return null;
                    }
                    String inside = path.substring(i + 1, close).trim();
                    if ((inside.startsWith("'") && inside.endsWith("'"))
                            || (inside.startsWith("\"") && inside.endsWith("\""))) {
                        cur = accessProperty(cur, inside.substring(1, inside.length() - 1));
                    } else {
                        try {
                            cur = accessIndex(cur, Integer.parseInt(inside));
                        } catch (NumberFormatException e) {
                            cur = accessProperty(cur, inside);
                        }
                    }
                    i = close + 1;
                } else {
                    int start = i;
                    while (i < len && path.charAt(i) != '.' && path.charAt(i) != '[') {
                        i++;
                    }
                    String seg = path.substring(start, i).trim();
                    cur = accessProperty(cur, seg);
                }
            }
            return cur;
        }

        private static Object accessProperty(Object target, String prop) {
            if (target == null || prop == null) {
                return null;
            }
            if (target instanceof JsonObject obj) {
                return obj.has(prop) ? unwrapJson(obj.get(prop)) : null;
            }
            if (target instanceof Map<?, ?> map) {
                return map.get(prop);
            }
            if ("length".equals(prop)) {
                if (target instanceof String s) return (double) s.length();
                if (target instanceof JsonArray arr) return (double) arr.size();
                if (target instanceof List<?> list) return (double) list.size();
            }
            return null;
        }

        private static Object accessIndex(Object target, Object index) {
            if (target == null || index == null) {
                return null;
            }
            if (index instanceof String key) {
                return accessProperty(target, key);
            }
            int idx = (int) toDouble(index);
            if (idx < 0) {
                return null;
            }
            if (target instanceof JsonArray arr) {
                return idx < arr.size() ? unwrapJson(arr.get(idx)) : null;
            }
            if (target instanceof List<?> list) {
                return idx < list.size() ? list.get(idx) : null;
            }
            if (target instanceof JsonObject obj) {
                return accessProperty(obj, stringify(index));
            }
            if (target instanceof Map<?, ?> map) {
                return accessProperty(map, stringify(index));
            }
            return null;
        }

        private static Object unwrapJson(JsonElement el) {
            if (el == null || el.isJsonNull()) {
                return null;
            }
            if (el.isJsonPrimitive()) {
                JsonPrimitive p = el.getAsJsonPrimitive();
                if (p.isBoolean()) return p.getAsBoolean();
                if (p.isNumber()) return p.getAsDouble();
                return p.getAsString();
            }
            return el;
        }

        private static void requireArgs(String name, List<Object> args, int min, int max) {
            if (args.size() < min || args.size() > max) {
                if (min == max) {
                    throw new ExprException("Function '" + name + "' expects " + min + " argument(s), got " + args.size());
                }
                throw new ExprException("Function '" + name + "' expects " + min + ".." + max + " arguments, got " + args.size());
            }
        }

        private static boolean valuesEqual(Object a, Object b) {
            if (a == null && b == null) return true;
            if (a == null || b == null) return false;
            if (a instanceof Number na && b instanceof Number nb) {
                double da = na.doubleValue();
                double db = nb.doubleValue();
                return !Double.isNaN(da) && !Double.isNaN(db) && da == db;
            }
            if (a instanceof Boolean ba && b instanceof Boolean bb) {
                return ba.booleanValue() == bb.booleanValue();
            }
            if (a instanceof String sa && b instanceof String sb) {
                return sa.equals(sb);
            }
            if (a instanceof JsonElement ja && b instanceof JsonElement jb) {
                return ja.equals(jb);
            }
            return a.equals(b);
        }

        private static int compareNumbers(Object a, Object b) {
            if (a instanceof String sa && b instanceof String sb) {
                return sa.compareTo(sb);
            }
            double da = toDouble(a);
            double db = toDouble(b);
            if (Double.isNaN(da) || Double.isNaN(db)) {
                return Integer.MIN_VALUE;
            }
            return Double.compare(da, db);
        }

        private static double toDouble(Object v) {
            if (v == null) return Double.NaN;
            if (v instanceof Number n) return n.doubleValue();
            if (v instanceof Boolean b) return b ? 1.0 : 0.0;
            if (v instanceof String s) {
                try {
                    return Double.parseDouble(s.trim());
                } catch (NumberFormatException e) {
                    return Double.NaN;
                }
            }
            return Double.NaN;
        }

        private static double[] toVec3(Object v) {
            if (v instanceof JsonObject obj) {
                double x = getDouble(obj, "x", Double.NaN);
                double y = getDouble(obj, "y", 0.0);
                double z = getDouble(obj, "z", Double.NaN);
                return (Double.isNaN(x) || Double.isNaN(z)) ? null : new double[]{x, y, z};
            }
            if (v instanceof Map<?, ?> map) {
                double x = toDouble(map.get("x"));
                double y = map.containsKey("y") ? toDouble(map.get("y")) : 0.0;
                double z = toDouble(map.get("z"));
                return (Double.isNaN(x) || Double.isNaN(z)) ? null : new double[]{x, y, z};
            }
            if (v instanceof JsonArray arr && arr.size() >= 2) {
                double x = arr.get(0).isJsonPrimitive() ? arr.get(0).getAsDouble() : Double.NaN;
                double y = arr.size() >= 3 && arr.get(1).isJsonPrimitive() ? arr.get(1).getAsDouble() : 0.0;
                double z = arr.size() >= 3
                        ? (arr.get(2).isJsonPrimitive() ? arr.get(2).getAsDouble() : Double.NaN)
                        : (arr.get(1).isJsonPrimitive() ? arr.get(1).getAsDouble() : Double.NaN);
                return (Double.isNaN(x) || Double.isNaN(z)) ? null : new double[]{x, y, z};
            }
            if (v instanceof List<?> list && list.size() >= 2) {
                double x = toDouble(list.get(0));
                double y = list.size() >= 3 ? toDouble(list.get(1)) : 0.0;
                double z = list.size() >= 3 ? toDouble(list.get(2)) : toDouble(list.get(1));
                return (Double.isNaN(x) || Double.isNaN(z)) ? null : new double[]{x, y, z};
            }
            return null;
        }

        private static String stringify(Object v) {
            if (v == null) return "";
            if (v instanceof String s) return s;
            if (v instanceof Number n) {
                double d = n.doubleValue();
                if (Double.isFinite(d) && d == Math.rint(d) && Math.abs(d) < 9.0e15) {
                    return Long.toString((long) d);
                }
                return n.toString();
            }
            return String.valueOf(v);
        }

        private static String normalizeId(String raw) {
            String trimmed = raw.trim().toLowerCase(Locale.ROOT);
            return trimmed.contains(":") ? trimmed : "minecraft:" + trimmed;
        }

        private static JsonObject getObject(JsonObject parent, String key) {
            if (parent == null || !parent.has(key) || !parent.get(key).isJsonObject()) {
                return null;
            }
            return parent.getAsJsonObject(key);
        }

        private static String getString(JsonObject parent, String key) {
            if (parent == null || !parent.has(key) || !parent.get(key).isJsonPrimitive()) {
                return null;
            }
            return parent.get(key).getAsString();
        }

        private static int getInt(JsonObject parent, String key, int def) {
            if (parent == null || !parent.has(key) || !parent.get(key).isJsonPrimitive()) {
                return def;
            }
            try {
                return parent.get(key).getAsInt();
            } catch (Exception e) {
                return def;
            }
        }

        private static long getLong(JsonObject parent, String key, long def) {
            if (parent == null || !parent.has(key) || !parent.get(key).isJsonPrimitive()) {
                return def;
            }
            try {
                return parent.get(key).getAsLong();
            } catch (Exception e) {
                return def;
            }
        }

        private static double getDouble(JsonObject parent, String key, double def) {
            if (parent == null || !parent.has(key) || !parent.get(key).isJsonPrimitive()) {
                return def;
            }
            try {
                return parent.get(key).getAsDouble();
            } catch (Exception e) {
                return def;
            }
        }
    }
}
