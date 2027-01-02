import java.lang.reflect.Proxy;

public final class NativeApiProbe {
    private static final String PACKAGE = "ee.carlrobert.codegpt.integrations.";

    public static void main(String[] args) throws Exception {
        var build = args[0];
        var loader = NativeApiProbe.class.getClassLoader();
        var api = Class.forName(PACKAGE + "TerminalBlockApi");
        var companion = api.getField("Companion").get(null);
        var resolve = companion.getClass().getMethod("resolve", ClassLoader.class);
        var bridge = resolve.invoke(companion, loader);
        if ((bridge == null) != build.contains("-252.")) throw new AssertionError("Terminal API on " + build);
        if (resolve.invoke(companion, new ClassLoader(null) {}) != null) throw new AssertionError("Missing API");
        if (bridge != null) {
            var offset = Class.forName("org.jetbrains.plugins.terminal.view.TerminalOffset");
            var end = offset.getMethod("of", long.class).invoke(null, 27L);
            var start = api.getMethod("before", Object.class, long.class).invoke(bridge, end, 15L);
            if (!Long.valueOf(12L).equals(api.getMethod("position", Object.class).invoke(bridge, start))) {
                throw new AssertionError("Offset conversion");
            }
            var viewType = Class.forName("com.intellij.terminal.frontend.view.TerminalView");
            var selectionType = Class.forName("com.intellij.terminal.frontend.view.TerminalTextSelection");
            var modelType = Class.forName("com.intellij.terminal.frontend.view.TerminalTextSelectionModel");
            var count = new java.util.concurrent.atomic.AtomicInteger();
            var model = Proxy.newProxyInstance(loader, new Class<?>[]{modelType}, (proxy, method, arguments) -> {
                if (!method.getName().equals("updateSelection")) throw new AssertionError(method);
                var from = selectionType.getMethod("getStartOffset").invoke(arguments[0]);
                var to = selectionType.getMethod("getEndOffset").invoke(arguments[0]);
                if (!start.equals(from) || !end.equals(to)) throw new AssertionError("Changed selection");
                count.incrementAndGet();
                return null;
            });
            var view = Proxy.newProxyInstance(loader, new Class<?>[]{viewType}, (proxy, method, arguments) -> {
                if (method.getName().equals("getTextSelectionModel")) return model;
                throw new AssertionError(method);
            });
            api.getMethod("select", Object.class, Object.class, Object.class).invoke(bridge, view, start, end);
            if (count.get() != 1) throw new AssertionError("Incorrect update count");
            var outputType = Class.forName("org.jetbrains.plugins.terminal.view.TerminalOutputModel");
            var output = Proxy.newProxyInstance(loader, new Class<?>[]{outputType}, (proxy, method, arguments) -> {
                if (method.getName().equals("getText") && start.equals(arguments[0]) && end.equals(arguments[1])) {
                    return "synthetic";
                }
                throw new AssertionError(method);
            });
            if (!"synthetic".equals(api.getMethod("text", Object.class, Object.class, Object.class)
                    .invoke(bridge, output, start, end))) throw new AssertionError("Expected synthetic output");
        }
        if (build.startsWith("IU-")) {
            var source = Class.forName("com.intellij.database.model.RawDataSource");
            var check = Class.forName(PACKAGE + "DatabaseObjectsAdapterKt").getMethod("projectSource", source);
            for (boolean global : new boolean[]{true, false}) {
                var fixture = Proxy.newProxyInstance(loader, new Class<?>[]{source}, (proxy, method, arguments) -> {
                    if (method.getName().equals("isGlobal") && build.matches("IU-25[23]\\..*")) return global;
                    if (method.getName().equals("getStorageScope")) {
                        return method.getReturnType().getField(global ? "DSSS_APPLICATION" : "DSSS_PROJECT").get(null);
                    }
                    throw new AssertionError(method);
                });
                if (check.invoke(null, fixture).equals(global)) throw new AssertionError("Wrong scope");
            }
        }
        System.out.println(build + " OK");
    }
}
