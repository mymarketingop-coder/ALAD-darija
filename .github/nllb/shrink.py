"""Makes NLLB fit in a phone: the last step of the decoder multiplies in 8 bits
instead of first turning its 256 206 x 1024 table into 1 GB of decimals."""
import sys
import onnx
from onnx import helper, TensorProto

source, result = sys.argv[1:]
model = onnx.load(source)
changed = 0

def patch(graph):
    global changed
    for node in graph.node:
        for attribute in node.attribute:
            if attribute.type == onnx.AttributeProto.GRAPH:
                patch(attribute.g)
    nodes = list(graph.node)
    for dq in nodes:
        if dq.op_type != "DequantizeLinear" or dq.input[0] != "model.shared.weight_transposed_quantized":
            continue
        for mm in [n for n in nodes if n.op_type == "MatMul" and n.input[1] == dq.output[0]]:
            x, out, p = mm.input[0], mm.output[0], mm.output[0] + "_int"
            new = [
                helper.make_node("DynamicQuantizeLinear", [x], [p + "_x", p + "_xs", p + "_xz"], name=p + "_q"),
                helper.make_node("MatMulInteger", [p + "_x", dq.input[0], p + "_xz", dq.input[2]], [p + "_y"], name=p + "_mm"),
                helper.make_node("Cast", [p + "_y"], [p + "_f"], to=TensorProto.FLOAT, name=p + "_cast"),
                helper.make_node("Mul", [p + "_xs", dq.input[1]], [p + "_s"], name=p + "_scale"),
                helper.make_node("Mul", [p + "_f", p + "_s"], [out], name=p + "_out"),
            ]
            rest = [n for n in graph.node if n.name not in (mm.name, dq.name)]
            at = list(graph.node).index(mm) - 1
            rest[at:at] = new
            del graph.node[:]
            graph.node.extend(rest)
            changed += 1

patch(model.graph)
assert changed == 2, f"expected the two branches, changed {changed}"
onnx.save(model, result)
print("patched", changed)
