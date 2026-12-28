import sys, resource, urllib.request, os, subprocess, json
import numpy as np

if len(sys.argv) == 1:
    base = "https://huggingface.co/Xenova/nllb-200-distilled-600M/resolve/main/onnx/"
    names = ["encoder_model_quantized.onnx", "decoder_model_merged_quantized.onnx", "decoder_model_quantized.onnx"]
    for n in names:
        urllib.request.urlretrieve(base + n, n)
        print(n, os.path.getsize(n) >> 20, "MB on disk", flush=True)
    for n in names:
        for mode in ("basic", "none"):
            subprocess.run([sys.executable, __file__, n, mode])
    sys.exit()

import onnxruntime as ort
name, mode = sys.argv[1:]
o = ort.SessionOptions()
o.enable_cpu_mem_arena = False
o.enable_mem_pattern = False
o.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_BASIC if mode == "basic" else ort.GraphOptimizationLevel.ORT_DISABLE_ALL
o.add_session_config_entry("session.disable_prepacking", "1")
o.intra_op_num_threads = 4
def peak(): return resource.getrusage(resource.RUSAGE_SELF).ru_maxrss // 1024
before = peak()
s = ort.InferenceSession(name, o, providers=["CPUExecutionProvider"])
loaded = peak()
feed = {}
for i in s.get_inputs():
    if i.name == "input_ids": feed[i.name] = np.ones((1, 20), np.int64)
    elif "mask" in i.name: feed[i.name] = np.ones((1, 20), np.int64)
    elif i.name == "encoder_hidden_states": feed[i.name] = np.ones((1, 20, 1024), np.float32)
    elif i.name == "use_cache_branch": feed[i.name] = np.array([False])
    else: feed[i.name] = np.zeros((1, 16, 0, 64), np.float32)
s.run(None, feed)
print(f"{name} [{mode}] python={before} MB, after load={loaded} MB, after one run={peak()} MB", flush=True)
