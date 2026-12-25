package ai.onnxruntime;

import java.nio.Buffer;
import java.nio.FloatBuffer;
import java.nio.LongBuffer;

/** A tensor without native code: see {@link OrtSession}. Copies as the real one does. */
public class OnnxTensor implements OnnxValue {
    private final float[] floats;
    private final long[] longs;
    private final long[] shape;
    private boolean closed;

    private OnnxTensor(float[] floats, long[] longs, long[] shape) {
        this.floats = floats;
        this.longs = longs;
        this.shape = shape.clone();
        long size = 1;
        for (long d : shape) {
            size *= d;
        }
        if (size != (floats != null ? floats.length : longs.length)) {
            throw new IllegalArgumentException("shape " + java.util.Arrays.toString(shape));
        }
    }

    public static OnnxTensor createTensor(OrtEnvironment env, FloatBuffer data, long[] shape) throws OrtException {
        final float[] copy = new float[data.remaining()];
        data.duplicate().get(copy);
        return new OnnxTensor(copy, null, shape);
    }

    public static OnnxTensor createTensor(OrtEnvironment env, LongBuffer data, long[] shape) throws OrtException {
        final long[] copy = new long[data.remaining()];
        data.duplicate().get(copy);
        return new OnnxTensor(null, copy, shape);
    }

    public FloatBuffer getFloatBuffer() {
        checkOpen();
        return floats == null ? null : FloatBuffer.wrap(floats.clone());
    }

    public LongBuffer getLongBuffer() {
        checkOpen();
        return longs == null ? null : LongBuffer.wrap(longs.clone());
    }

    @Override
    public TensorInfo getInfo() {
        checkOpen();
        return floats != null
                ? new TensorInfo(shape.clone(), OnnxJavaType.FLOAT,
                        TensorInfo.OnnxTensorType.ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT)
                : new TensorInfo(shape.clone(), OnnxJavaType.INT64,
                        TensorInfo.OnnxTensorType.ONNX_TENSOR_ELEMENT_DATA_TYPE_INT64);
    }

    private void checkOpen() {
        if (closed) {
            throw new IllegalStateException("closed tensor");
        }
    }

    @Override
    public OnnxValueType getType() {
        return OnnxValueType.ONNX_TYPE_TENSOR;
    }

    @Override
    public Object getValue() {
        final Buffer b = floats != null ? getFloatBuffer() : getLongBuffer();
        return b.array();
    }

    @Override
    public boolean isClosed() {
        return closed;
    }

    @Override
    public void close() {
        closed = true;
    }
}
