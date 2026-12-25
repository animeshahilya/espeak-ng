package ai.onnxruntime;

import java.io.File;
import java.nio.ByteBuffer;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Opens the models a test registered, by file name: see {@link OrtSession}. */
public final class OrtEnvironment implements AutoCloseable {
    /** File name -> the model it stands for. */
    public static final Map<String, OrtSession.Graph> MODELS = new ConcurrentHashMap<>();
    private static final OrtEnvironment INSTANCE = new OrtEnvironment();

    private OrtEnvironment() {
    }

    public static OrtEnvironment getEnvironment() {
        return INSTANCE;
    }

    public String getVersion() {
        return "test";
    }

    public OrtSession createSession(String path, OrtSession.SessionOptions options) throws OrtException {
        final OrtSession.Graph graph = MODELS.get(new File(path).getName());
        if (graph == null) {
            throw new OrtException("not a model: " + path);
        }
        return new OrtSession(graph);
    }

    public OrtSession createSession(ByteBuffer model, OrtSession.SessionOptions options) throws OrtException {
        throw new OrtException("the test runtime writes no optimized copies");
    }

    @Override
    public void close() {
        // Nothing to free.
    }
}
