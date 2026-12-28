import onnx, urllib.request, numpy as np
base = "https://huggingface.co/Xenova/nllb-200-distilled-600M/resolve/main/onnx/"
for name in ["decoder_model_merged_quantized.onnx", "encoder_model_quantized.onnx"]:
    urllib.request.urlretrieve(base + name, name)
    m = onnx.load(name)
    def walk(graph, path):
        init = {i.name: i for i in graph.initializer}
        for i in graph.initializer:
            n = int(np.prod(i.dims))
            if n > 10_000_000: print(" big", path, i.name, list(i.dims), i.data_type)
        for node in graph.node:
            if node.op_type in ("DequantizeLinear",) and any("shared" in x or "lm_head" in x for x in node.input):
                users = [(c.op_type, c.name) for c in graph.node if node.output[0] in c.input]
                print(" DQ", path, list(node.input), list(node.output), users)
            if any(("shared" in x or "lm_head" in x or "embed_tokens" in x) for x in node.input):
                print(" use", path, node.op_type, node.name, list(node.input))
            for a in node.attribute:
                if a.type == onnx.AttributeProto.GRAPH: walk(a.g, path + "/" + node.name + ":" + a.name)
    print(name, "outputs", [o.name for o in m.graph.output][:2])
    walk(m.graph, "")
