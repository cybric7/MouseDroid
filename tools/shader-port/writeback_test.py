import sys, os, warnings
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__))); warnings.filterwarnings('ignore')
import UnityPy
from convert import Converter, plan_shader, assemble_shader
from ushader import PLAT_D3D, PLAT_VULKAN, platform_entries, subprograms
from ublob import parse_subprogram
src, dst, cache = sys.argv[1:4]
UnityPy.config.FALLBACK_UNITY_VERSION = '6000.3.13f1'
env = UnityPy.load(src)
conv = Converter(cache)
todo = []
for obj in env.objects:
    if obj.type.name == 'Shader':
        tt = obj.read_typetree()
        if PLAT_D3D in tt['platforms']:
            todo.append((obj, tt, plan_shader(tt, conv)))
conv.run()
for obj, tt, plan in todo:
    print(tt['m_ParsedForm']['m_Name'], assemble_shader(tt, plan, conv)[:2])
    obj.save_typetree(tt)
open(dst, 'wb').write(env.file.save())
# re-read
env2 = UnityPy.load(dst)
for obj in env2.objects:
    if obj.type.name == 'Shader':
        tt = obj.read_typetree()
        ents = platform_entries(tt, PLAT_VULKAN)
        n = sum(len(subprograms(ps['progVertex'], PLAT_VULKAN)) for ss in tt['m_ParsedForm']['m_SubShaders'] for ps in ss['m_Passes'])
        parse_subprogram(ents[subprograms(tt['m_ParsedForm']['m_SubShaders'][0]['m_Passes'][0]['progVertex'], PLAT_VULKAN)[0][2]['m_BlobIndex']])
        print('reread', tt['m_ParsedForm']['m_Name'], tt['platforms'], n, 'programs')
print(os.path.getsize(src), '->', os.path.getsize(dst))
