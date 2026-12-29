# Record of how the .json next to this file was made. No build, test or application code runs it, and the devcontainer
# must not gain Python packages for it. To regenerate after a model change, run it on another machine or in a throwaway container.
# Usage: generate.py <folder with the pinned model files> <output.json>. Needs torch, transformers, tokenizers, onnxruntime.
# Token ids come from the pinned tokenizer.json on stripped text, truncated to 512; vectors are CLS-pooled and L2-normalised.
# Reference vectors from the ORIGINAL weights (safetensors, float32) via PyTorch, plus python-onnxruntime on model.onnx.
import json,sys,numpy as np,torch
from transformers import AutoTokenizer,AutoModel
import onnxruntime as ort
from tokenizers import Tokenizer
M=sys.argv[1]
en="The quarterly maintenance report covers pumps, valves and pressure tests carried out in the northern plant. "
T=[
 "overnight stay in Hamburg",
 "Hotel Alster, Hamburg. Rechnung Nr. 4711. Übernachtung mit Frühstück, 2 Nächte, Einzelzimmer, 238,00 EUR inkl. MwSt.",
 "Facture de restaurant : deux menus du jour, une bouteille d'eau minérale, total 47,50 €",
 "Recibo de gasolina, estación de servicio Repsol, 40 litros de diésel",
 "电子发票：北京酒店住宿两晚，共计人民币八百元整。感谢您的光临！",
 "東京のホテルに二泊しました。領収書を添付します。",
 "서울 호텔 영수증, 2박",
 "إيصال فندق في القاهرة لليلتين",
 "Счёт за гостиницу в Москве, две ночи",
 "Účtenka z restaurace v Praze",
 "a", "   leading and trailing   spaces\n\nand\tblank lines \r\n",
 "ﬁne ligatures, ½ fractions, ①②, ＦＵＬＬＷＩＤＴＨ, e\u0301 combining, emoji 😀👩‍👩‍👧, zero\u200bwidth",
 "https://example.com/a?b=c&d=%20 C:\\Users\\x\\report_final(2).pdf <s> </s> <mask>",
 "", en*15, en*60, "北京酒店住宿发票"*120,
]
tok=AutoTokenizer.from_pretrained(M); mdl=AutoModel.from_pretrained(M,dtype=torch.float32,add_pooling_layer=False).eval()
raw=Tokenizer.from_file(M+'/tokenizer.json')
so=ort.SessionOptions();so.intra_op_num_threads=2
s=ort.InferenceSession(M+"/model.onnx",so,providers=["CPUExecutionProvider"])
print("onnx inputs",[(i.name,i.type,i.shape) for i in s.get_inputs()],"outputs",[(o.name,o.shape) for o in s.get_outputs()])
out=[];worst=1
for t in T:
    f=raw.encode(t.strip()).ids; n=len(f)
    if f!=tok(t)["input_ids"]: print("  tokenizer.json (stripped) differs from transformers:",repr(t[:60]))
    if n>512: f=f[:511]+[2]
    ids=torch.tensor([f]);am=torch.ones_like(ids)
    with torch.no_grad(): v=mdl(input_ids=ids,attention_mask=am).last_hidden_state[0,0].numpy()
    v=v/np.linalg.norm(v)
    feed={"input_ids":ids.numpy(),"attention_mask":am.numpy(),"token_type_ids":np.zeros_like(ids.numpy())}
    feed={i.name:feed[i.name] for i in s.get_inputs()}
    o=s.run(None,feed)[0][0,0];o=o/np.linalg.norm(o)
    c=float(v@o);worst=min(worst,c);print(ids.shape[1],round(c,7),float(abs(v-o).max()),repr(t[:30]))
    out.append({"text":t,"ids":ids[0].tolist(),"fullTokens":n,"vector":[float(x) for x in v]})
print("worst cosine torch vs python-onnx",worst)
json.dump(out,open(sys.argv[2],"w"),ensure_ascii=False)
