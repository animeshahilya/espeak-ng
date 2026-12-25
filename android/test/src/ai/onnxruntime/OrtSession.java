package ai.onnxruntime;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * ONNX Runtime for the JVM tests: the three classes that need its native
 * library ({@link OrtEnvironment}, OrtSession, {@link OnnxTensor}), which the
 * app's build of it has for arm64 only. Test classes come first on the class
 * path, so PiperEngine and PiperModel run unchanged over a {@link Graph}
 * written in Java. The rest of the package is the real one.
 */
public class OrtSession implements AutoCloseable {
    /** A model in Java. */
    public interface Graph {
        Set<String> inputs();

        List<String> outputs();

        /** @return the outputs, in the order of {@link #outputs} */
        List<OnnxTensor> run(Map<String, OnnxTensor> inputs) throws OrtException;
    }

    private final Graph graph;
    private boolean closed;

    public OrtSession(Graph graph) {
        this.graph = graph;
    }

    public Set<String> getInputNames() {
        return graph.inputs();
    }

    public Set<String> getOutputNames() {
        return new java.util.LinkedHashSet<>(graph.outputs());
    }

    public Result run(Map<String, OnnxTensor> inputs, RunOptions options) throws OrtException {
        if (closed || options.closed) {
            throw new IllegalStateException("closed session or options");
        }
        if (options.terminate) {
            throw new OrtException("Exiting due to terminate flag being set to true.");
        }
        if (!inputs.keySet().equals(graph.inputs())) {
            throw new OrtException("inputs " + inputs.keySet() + ", the model takes " + graph.inputs());
        }
        final Map<String, OnnxValue> out = new LinkedHashMap<>();
        final List<OnnxTensor> values = graph.run(inputs);
        for (int i = 0; i < values.size(); i++) {
            out.put(graph.outputs().get(i), values.get(i));
        }
        return new Result(out);
    }

    @Override
    public void close() throws OrtException {
        closed = true;
    }

    public static class Result implements AutoCloseable {
        private final Map<String, OnnxValue> values;

        Result(Map<String, OnnxValue> values) {
            this.values = values;
        }

        public OnnxValue get(int i) {
            return new ArrayList<>(values.values()).get(i);
        }

        public Optional<OnnxValue> get(String name) {
            return Optional.ofNullable(values.get(name));
        }

        public int size() {
            return values.size();
        }

        @Override
        public void close() {
            for (OnnxValue v : values.values()) {
                v.close();
            }
        }
    }

    public static class RunOptions implements AutoCloseable {
        private volatile boolean terminate;
        private volatile boolean closed;

        public void setTerminate(boolean terminate) throws OrtException {
            if (closed) {
                throw new IllegalStateException("closed options");
            }
            this.terminate = terminate;
        }

        public void addRunConfigEntry(String key, String value) throws OrtException {
            // Memory settings: nothing to do here.
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    public static class SessionOptions implements AutoCloseable {
        public enum ExecutionMode { SEQUENTIAL, PARALLEL }

        public enum OptLevel { NO_OPT, BASIC_OPT, EXTENDED_OPT, ALL_OPT }

        public void setExecutionMode(ExecutionMode mode) throws OrtException {
        }

        public void setOptimizationLevel(OptLevel level) throws OrtException {
        }

        public void setIntraOpNumThreads(int threads) throws OrtException {
        }

        public void setInterOpNumThreads(int threads) throws OrtException {
        }

        public void setMemoryPatternOptimization(boolean on) throws OrtException {
        }

        public void setOptimizedModelFilePath(String path) throws OrtException {
        }

        public void addConfigEntry(String key, String value) throws OrtException {
        }

        @Override
        public void close() {
        }
    }
}
