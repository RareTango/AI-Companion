#!/usr/bin/env python3
"""Fine-tunes a model on everything the companion is: her chats, memories, thoughts and personality.

The PC client runs this with the dataset it exports (training/dataset.jsonl). It prints
lines the client reads:
    PHASE <text>       what it's doing now
    PROGRESS <0..1>    how far along training is
    ERROR <text>       why it stopped
and writes <out>/result.json: {"gguf": "<path>", "ollama": "<name or empty>"}.

It uses Unsloth when it's installed (fast, low memory, NVIDIA only), otherwise plain
Hugging Face transformers + PEFT (LoRA), which also runs on the CPU (slowly).
"""
import argparse
import json
import math
import os
import random
import shutil
import subprocess
import sys
import time


def say(kind, text):
    print(f"{kind} {text}", flush=True)


def phase(text):
    say("PHASE", text)


def fail(text):
    say("ERROR", text)
    sys.exit(1)


def load_dataset(path):
    rows = []
    with open(path, encoding="utf-8") as f:
        for i, line in enumerate(f, 1):
            line = line.strip()
            if not line:
                continue
            try:
                obj = json.loads(line)
            except json.JSONDecodeError as e:
                fail(f"Line {i} of the dataset isn't valid JSON: {e}")
            msgs = obj.get("messages") or []
            if any(m.get("role") == "assistant" and m.get("content") for m in msgs):
                rows.append(msgs)
    return rows


def apply_template(tok, messages, add_generation_prompt=False):
    kwargs = dict(tokenize=False, add_generation_prompt=add_generation_prompt)
    try:
        # Qwen3 and other hybrid-thinking models: train the plain (non-thinking) style she talks in.
        return tok.apply_chat_template(messages, enable_thinking=False, **kwargs)
    except TypeError:
        return tok.apply_chat_template(messages, **kwargs)
    except Exception:
        # Templates without a system role (e.g. some Gemma versions): fold it into the first user turn.
        if messages and messages[0]["role"] == "system":
            rest = [dict(m) for m in messages[1:]]
            if rest and rest[0]["role"] == "user":
                rest[0]["content"] = messages[0]["content"] + "\n\n" + rest[0]["content"]
            return tok.apply_chat_template(rest, **kwargs)
        raise


def encode(tok, messages, max_len):
    """Tokenizes one conversation so that only her replies are trained on.

    Each assistant turn's tokens are found by rendering the conversation up to that turn
    with and without the reply: everything in between is hers.
    """
    ids, labels = [], []
    prev = ""
    for i, m in enumerate(messages):
        if m["role"] != "assistant":
            continue
        before = apply_template(tok, messages[:i], add_generation_prompt=True)
        upto = apply_template(tok, messages[: i + 1])
        if not before.startswith(prev) or not upto.startswith(before):
            # A template that rewrites earlier turns (some strip old <think> blocks): fall back to
            # training on the whole rendered conversation's last reply only.
            prompt_ids = tok(apply_template(tok, messages[:i], add_generation_prompt=True), add_special_tokens=False)["input_ids"]
            full_ids = tok(upto, add_special_tokens=False)["input_ids"]
            ids, labels = full_ids, [-100] * len(prompt_ids) + full_ids[len(prompt_ids):]
            prev = upto
            continue
        ctx = tok(before[len(prev):], add_special_tokens=False)["input_ids"]
        reply = tok(upto[len(before):], add_special_tokens=False)["input_ids"]
        ids += ctx + reply
        labels += [-100] * len(ctx) + reply
        prev = upto
    if len(ids) > max_len:
        # Keep the end: the newest replies, which carry who she is now.
        ids, labels = ids[-max_len:], labels[-max_len:]
    if not any(l != -100 for l in labels):
        return None
    return {"input_ids": ids, "labels": labels}


def find_llama_cpp(work):
    for d in (os.environ.get("LLAMA_CPP_DIR"), os.path.join(work, "llama.cpp")):
        if d and os.path.exists(os.path.join(d, "convert_hf_to_gguf.py")):
            return d
    dest = os.path.join(work, "llama.cpp")
    phase("Downloading the llama.cpp converter (once)")
    try:
        subprocess.run(["git", "clone", "--depth", "1", "https://github.com/ggml-org/llama.cpp", dest], check=True)
    except Exception as e:
        fail(f"Couldn't download llama.cpp to convert the model ({e}). Install git, or set LLAMA_CPP_DIR to a llama.cpp folder.")
    return dest


def find_quantize(llama):
    names = ["llama-quantize", "llama-quantize.exe"]
    candidates = [shutil.which(n) for n in names]
    for sub in ("build/bin", "build/bin/Release", "."):
        candidates += [os.path.join(llama, sub, n) for n in names]
    return next((c for c in candidates if c and os.path.exists(c)), None)


def export_hf_to_gguf(merged_dir, out_dir, name, quant, work):
    llama = find_llama_cpp(work)
    quant = quant.lower()
    quantizer = find_quantize(llama) if quant != "q8_0" else None
    if quant != "q8_0" and not quantizer:
        print(f"llama-quantize wasn't found, so the model is saved as Q8_0 (bigger, same quality). "
              f"Build llama.cpp or put llama-quantize on PATH to get {quant.upper()}.", flush=True)
    # llama-quantize only shrinks from full precision, so convert to F16 first when it will run.
    outtype = "f16" if quantizer else "q8_0"
    phase("Converting to GGUF")
    tmp = os.path.join(out_dir, f"{name}.{outtype}.gguf")
    try:
        subprocess.run([sys.executable, os.path.join(llama, "convert_hf_to_gguf.py"), merged_dir,
                        "--outfile", tmp, "--outtype", outtype], check=True)
    except subprocess.CalledProcessError:
        fail("Converting to GGUF failed. Try: pip install -r requirements.txt inside the llama.cpp folder, then train again.")
    final = os.path.join(out_dir, name + ".gguf")
    if quantizer:
        phase(f"Shrinking to {quant.upper()}")
        try:
            subprocess.run([quantizer, tmp, final, quant.upper()], check=True)
            os.remove(tmp)
            return final
        except subprocess.CalledProcessError:
            print("Shrinking failed; keeping the full-size (F16) model.", flush=True)
    os.replace(tmp, final)
    return final


def add_to_ollama(gguf, name, system_prompt):
    exe = shutil.which("ollama")
    if not exe:
        return ""
    phase("Adding her to Ollama")
    modelfile = os.path.join(os.path.dirname(gguf), "Modelfile")
    with open(modelfile, "w", encoding="utf-8") as f:
        f.write(f"FROM {os.path.abspath(gguf)}\n")
        f.write("PARAMETER temperature 0.8\nPARAMETER num_ctx 8192\n")
        if system_prompt:
            f.write('SYSTEM """' + system_prompt.replace('"""', "'''") + '"""\n')
    try:
        subprocess.run([exe, "create", name, "-f", modelfile], check=True)
        return name
    except Exception as e:
        print(f"ollama create failed: {e}", flush=True)
        return ""


class Progress:
    """A transformers callback that prints PROGRESS lines."""

    def __init__(self):
        from transformers import TrainerCallback

        class CB(TrainerCallback):
            def on_step_end(self, args, state, control, **kw):
                if state.max_steps:
                    say("PROGRESS", f"{state.global_step / state.max_steps:.4f}")

            def on_log(self, args, state, control, logs=None, **kw):
                if logs and "loss" in logs:
                    print(f"step {state.global_step}/{state.max_steps} loss {logs['loss']:.4f}", flush=True)

        self.cb = CB()


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--data", required=True, help="dataset.jsonl from the PC client")
    ap.add_argument("--base", default="unsloth/Qwen3-4B-Instruct-2507", help="Hugging Face model id or folder")
    ap.add_argument("--epochs", type=float, default=2)
    ap.add_argument("--quant", default="q4_k_m", help="q4_k_m, q5_k_m or q8_0")
    ap.add_argument("--out", default="out")
    ap.add_argument("--name", default="companion-tuned")
    ap.add_argument("--ollama", action="store_true", help="also add the model to Ollama")
    ap.add_argument("--max-len", type=int, default=2048)
    ap.add_argument("--lr", type=float, default=2e-4)
    ap.add_argument("--rank", type=int, default=16)
    ap.add_argument("--batch", type=int, default=8, help="examples per optimizer step")
    ap.add_argument("--no-unsloth", action="store_true")
    ap.add_argument("--dry-run", action="store_true", help="check the dataset and tokenizer, then stop")
    args = ap.parse_args()

    out_dir = os.path.abspath(args.out)
    work = os.path.dirname(out_dir)
    os.makedirs(out_dir, exist_ok=True)
    result_file = os.path.join(out_dir, "result.json")
    if os.path.exists(result_file):
        os.remove(result_file)

    phase("Reading her memories and chats")
    rows = load_dataset(args.data)
    if len(rows) < 10:
        fail(f"Only {len(rows)} examples. Chat with her a bit more (or add memories) before training.")
    print(f"{len(rows)} examples", flush=True)
    system_prompt = next((m["content"] for r in rows for m in r if m["role"] == "system"), "")

    try:
        import torch
    except ImportError:
        fail("PyTorch isn't installed. Use 'Install training tools' first.")
    gpu = torch.cuda.is_available()
    print(f"Device: {torch.cuda.get_device_name(0) if gpu else 'CPU (this will be slow)'}", flush=True)

    use_unsloth = False
    if gpu and not args.no_unsloth:
        try:
            import unsloth  # noqa: F401  (must be imported before transformers to patch it)
            use_unsloth = True
        except Exception as e:
            print(f"Unsloth not available ({e}); using plain transformers + PEFT.", flush=True)

    phase(f"Loading {args.base}")
    if use_unsloth:
        from unsloth import FastLanguageModel
        model, tok = FastLanguageModel.from_pretrained(args.base, max_seq_length=args.max_len, load_in_4bit=True)
    else:
        from transformers import AutoModelForCausalLM, AutoTokenizer
        tok = AutoTokenizer.from_pretrained(args.base)
        model = None
    if tok.pad_token is None:
        tok.pad_token = tok.eos_token

    examples = [e for e in (encode(tok, r, args.max_len) for r in rows) if e]
    if not examples:
        fail("None of the examples could be tokenized with this model's chat template.")
    tokens = sum(len(e["input_ids"]) for e in examples)
    trained = sum(sum(1 for l in e["labels"] if l != -100) for e in examples)
    print(f"{len(examples)} examples, {tokens} tokens, {trained} of them her replies", flush=True)
    if args.dry_run:
        sample = examples[0]
        print("Sample (reply part):", tok.decode([t for t, l in zip(sample["input_ids"], sample["labels"]) if l != -100])[:400], flush=True)
        phase("Dry run finished")
        return

    if model is None:
        from peft import LoraConfig, get_peft_model
        dtype = torch.bfloat16 if gpu and torch.cuda.is_bf16_supported() else (torch.float16 if gpu else torch.float32)
        model = AutoModelForCausalLM.from_pretrained(args.base, dtype=dtype, device_map="auto" if gpu else None)
        model.gradient_checkpointing_enable()
        model.enable_input_require_grads()
        model = get_peft_model(model, LoraConfig(
            r=args.rank, lora_alpha=args.rank * 2, lora_dropout=0.05, task_type="CAUSAL_LM",
            target_modules=["q_proj", "k_proj", "v_proj", "o_proj", "gate_proj", "up_proj", "down_proj"]))
    else:
        model = FastLanguageModel.get_peft_model(
            model, r=args.rank, lora_alpha=args.rank * 2, lora_dropout=0,
            target_modules=["q_proj", "k_proj", "v_proj", "o_proj", "gate_proj", "up_proj", "down_proj"],
            use_gradient_checkpointing="unsloth")

    from datasets import Dataset
    from transformers import DataCollatorForSeq2Seq, Trainer, TrainingArguments

    random.seed(42)
    random.shuffle(examples)
    ds = Dataset.from_list(examples)
    per_device = 2 if gpu else 1
    accum = max(1, args.batch // per_device)
    steps = math.ceil(len(examples) / (per_device * accum) * args.epochs)
    phase(f"Training ({steps} steps)")
    targs = TrainingArguments(
        output_dir=os.path.join(work, "checkpoints"),
        per_device_train_batch_size=per_device,
        gradient_accumulation_steps=accum,
        num_train_epochs=args.epochs,
        learning_rate=args.lr,
        lr_scheduler_type="cosine",
        warmup_steps=max(1, steps // 20),
        logging_steps=max(1, steps // 50),
        save_strategy="no",
        report_to=[],
        bf16=gpu and torch.cuda.is_bf16_supported(),
        fp16=gpu and not torch.cuda.is_bf16_supported(),
        optim="adamw_8bit" if use_unsloth else "adamw_torch",
        remove_unused_columns=False,
        seed=42,
    )
    trainer = Trainer(
        model=model, args=targs, train_dataset=ds,
        data_collator=DataCollatorForSeq2Seq(tok, padding=True, label_pad_token_id=-100),
        callbacks=[Progress().cb],
    )
    started = time.time()
    trainer.train()
    print(f"Training took {(time.time() - started) / 60:.1f} minutes", flush=True)
    say("PROGRESS", "1")

    gguf = None
    if use_unsloth:
        phase("Saving and converting to GGUF")
        try:
            gdir = os.path.join(work, "gguf")
            model.save_pretrained_gguf(gdir, tok, quantization_method=args.quant.lower())
            made = sorted((os.path.join(gdir, f) for f in os.listdir(gdir) if f.endswith(".gguf")), key=os.path.getmtime)
            if made:
                gguf = os.path.join(out_dir, args.name + ".gguf")
                os.replace(made[-1], gguf)
        except Exception as e:
            print(f"Unsloth's GGUF export failed ({e}); converting with llama.cpp instead.", flush=True)
    if gguf is None:
        phase("Merging what she learned into the model")
        merged = os.path.join(work, "merged")
        if use_unsloth:
            model.save_pretrained_merged(merged, tok, save_method="merged_16bit")
        else:
            model = model.merge_and_unload()
            model.save_pretrained(merged, safe_serialization=True)
            tok.save_pretrained(merged)
        gguf = export_hf_to_gguf(merged, out_dir, args.name, args.quant, work)
        shutil.rmtree(merged, ignore_errors=True)

    ollama = add_to_ollama(gguf, args.name, system_prompt) if args.ollama else ""
    with open(result_file, "w", encoding="utf-8") as f:
        json.dump({"gguf": gguf, "ollama": ollama}, f)
    phase("Done")


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        fail("Stopped.")
    except SystemExit:
        raise
    except Exception as e:  # make sure the client sees why
        import traceback
        traceback.print_exc()
        fail(f"{type(e).__name__}: {e}")
