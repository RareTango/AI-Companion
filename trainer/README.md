# Training her brain

The PC client runs `train.py` for you (Training tab). These notes are for running it by hand.

## What it learns from

The client exports `training/dataset.jsonl` from her memory: one chat per line in the usual
`{"messages": [{"role": "system"|"user"|"assistant", "content": ...}]}` format.

- **Your real conversations**, in short windows, so she keeps the way she talks with you.
- **Every memory as practice questions** ("What's my sister's name?" → "Mia, of course!").
- **Her own thoughts and feelings**, written in the first person.
- **Who she is**: name, relationship, traits, likes and dislikes.

Only her replies are trained on; your messages and the system prompt are context.

## Running it

```
python -m venv venv
venv/bin/pip install -r requirements.txt   # Windows: venv\Scripts\pip
# NVIDIA card: pip install torch --index-url https://download.pytorch.org/whl/cu128 first, then: pip install unsloth
venv/bin/python train.py --data dataset.jsonl --base unsloth/Qwen3-4B-Instruct-2507 --name aiko-tuned --ollama
```

Options: `--epochs 2`, `--quant q4_k_m|q5_k_m|q8_0`, `--max-len 2048`, `--lr 2e-4`, `--rank 16`,
`--no-unsloth`, `--dry-run` (check the data and template, then stop).

The result is `out/<name>.gguf`. With `--ollama` and Ollama installed it's also added to Ollama
under that name. The phone can download the .gguf from the PC (Settings > PC link).

## What you need

- An NVIDIA card with ~8 GB of memory for 1.7B-4B models, 12 GB+ for 8B. Unsloth is used
  when it's installed; otherwise plain transformers + PEFT (LoRA).
- Without an NVIDIA card it runs on the CPU, which only makes sense for small models (0.6B-1.7B)
  and small datasets.
- Converting to GGUF uses llama.cpp's converter; it's downloaded once with git if `LLAMA_CPP_DIR`
  isn't set. To get Q4/Q5 sizes without Unsloth, `llama-quantize` must be on PATH or built in that
  folder; otherwise the model is kept at Q8_0.
