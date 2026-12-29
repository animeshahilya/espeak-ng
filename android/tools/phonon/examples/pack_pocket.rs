//! Pocket's model.safetensors as the .gguf the app downloads: the text model's layers in 8 bits,
//! the other tables in 16, and no voice encoder (voices come ready made).
//!   cargo run --release --example pack_pocket -- model.safetensors pocket-18m.gguf
use xn::quantized::{GgmlDType, QStorage, QTensor, gguf_file};
use xn::{CPU, TypedTensor, safetensors};

const IN_8_BITS: [&str; 4] = ["linear1.weight", "linear2.weight", "in_proj.weight", "out_proj.weight"];

fn main() -> Result<(), Box<dyn std::error::Error>> {
    let args: Vec<String> = std::env::args().collect();
    let tensors = safetensors::load_from_file(&args[1], &CPU)?;
    let mut names: Vec<_> = tensors.keys().collect();
    names.sort();
    let mut packed = vec![];
    for name in names {
        if name.starts_with("mimi.encoder") || name.starts_with("mimi.downsample") {
            continue;
        }
        let TypedTensor::F32(tensor) = &tensors[name] else { return Err(format!("{name} is not f32").into()) };
        let (numbers, shape) = (tensor.to_vec()?, tensor.shape().clone());
        let tensor = if name.starts_with("flow_lm.transformer.layers.") && IN_8_BITS.iter().any(|end| name.ends_with(end)) {
            QTensor::quantize_f32(&numbers, &shape, GgmlDType::Q8_0)?
        } else if shape.dims().len() > 1 {
            let halves: Vec<half::f16> = numbers.into_iter().map(half::f16::from_f32).collect();
            QTensor::new(QStorage::Cpu(Box::new(halves)), shape)?
        } else {
            QTensor::new(QStorage::Cpu(Box::new(numbers)), shape)?
        };
        packed.push((name.as_str(), tensor));
    }
    let tensors: Vec<(&str, &QTensor)> = packed.iter().map(|(name, tensor)| (*name, tensor)).collect();
    gguf_file::write(&mut std::io::BufWriter::new(std::fs::File::create(&args[2])?), &[], &tensors)?;
    Ok(())
}
