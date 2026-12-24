package cordis.fs;

import cordis.core.Component;
import cordis.core.Context;
import org.junit.jupiter.api.DynamicNode;
import org.junit.jupiter.api.DynamicContainer;
import org.junit.jupiter.api.DynamicTest;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.stream.Stream;

/**
 * 一组测试的收集器，对应 vitest 的 {@code describe} / {@code it}。
 */
public final class Suite {
    @FunctionalInterface
    public interface Body {
        void run() throws Throwable;
    }

    public static final class Node {
        final String name;
        final boolean container;
        final Body body;
        final List<Node> children = new ArrayList<>();

        Node(String name, boolean container, Body body) {
            this.name = name;
            this.container = container;
            this.body = body;
        }
    }

    public final Node root = new Node("", true, null);
    private Node current = root;

    public void describe(String name, boolean enabled, Runnable define) {
        if (!enabled) return;
        Node node = new Node(name, true, null);
        current.children.add(node);
        Node previous = current;
        current = node;
        define.run();
        current = previous;
    }

    public void describe(String name, Runnable define) {
        describe(name, true, define);
    }

    public void it(String name, boolean enabled, Body body) {
        if (!enabled) return;
        current.children.add(new Node(name, false, body));
    }

    public void it(String name, Body body) {
        it(name, true, body);
    }

    public Stream<DynamicNode> toDynamic() {
        return toDynamic(root);
    }

    private static Stream<DynamicNode> toDynamic(Node node) {
        return node.children.stream().map(child -> {
            if (child.container) {
                return (DynamicNode) org.junit.jupiter.api.DynamicContainer.dynamicContainer(child.name, toDynamic(child));
            }
            return (DynamicNode) org.junit.jupiter.api.DynamicTest.dynamicTest(child.name, () -> {
                try {
                    child.body.run();
                } catch (Throwable error) {
                    throw unwrap(error);
                }
            });
        });
    }

    public static Throwable unwrap(Throwable error) {
        while ((error instanceof CompletionException || error instanceof java.util.concurrent.ExecutionException
                || (error instanceof IOException && error.getCause() != null)) && error.getCause() != null) {
            error = error.getCause();
        }
        return error;
    }
}

