"""Make stub_kinds.txt: how each generated stub of the sound engine answers (gen_stubs.py).

Input: the tracer's signature list (work/sound/trace/aktrace_signatures.txt, made by
tools/sound/trace/gen_trace.py from the game's P/Invoke declarations on this PC). Output: one
line per entry point that must not simply return zero, with its kind:

  self   a getter of a sub-structure (returns its argument: the settings block itself)
  blob   new_<struct>: a zeroed block (mse_blob_new)
  free   delete_<struct>
  size   <struct>_GetSizeOf: 64
  one    returns AK_Success (spatial-audio geometry, output devices: accepted, not modelled)

Only names and kinds are written; the file is committed so the engine builds without the
game's assemblies. usage: make_stub_kinds.py <aktrace_signatures.txt> <stub_kinds.txt>
"""
import re, sys

DATA_POINTER = re.compile(r'_p[A-Z]\w*_get$|Ptr_get$|_pItem_get$')
ONE = re.compile(r'^CSharp_(Set|Unset|Remove|Clear)(Room|RoomPortal|Portal|Geometry|GeometryInstance|GameObjectInRoom|'
                 r'GameObjectRadius|ReflectionsOrder|DiffractionOrder|TransmissionOperation|ImageSource\w*|ImageSources\w*|'
                 r'EarlyReflections\w+|MultipleObstructionAndOcclusion|ObjectObstructionAndOcclusion|PortalObstructionAndOcclusion|'
                 r'PortalToPortalObstruction|GameObjectAuxSendValues|BusDevice\w*|OutputDeviceEffect|PanningRule\w*|'
                 r'SpeakerAngles\w*|VolumeThreshold|MaxNumVoicesLimit|BankLoadIOSettings|DecodedBankPath|Media|'
                 r'BusEffect\w*|ActorMixerEffect\w*|MixerPlugin\w*|BusConfig\w*|ObjectObstruction\w*|'
                 r'MultiplePositions\w*|ListenerSpatialization\w*|RandomSeed|GameObjectsInRoom\w*|'
                 r'ReverbZone|DistanceProbe)\b'
                 r'|^CSharp_(AddOutput\w*|RemoveOutput|ReplaceOutput|Prepare\w+|RegisterSpatialAudioListener|'
                 r'UnregisterSpatialAudioListener|ResetStochasticEngine|RemoveReverbZone|UnsetMedia|TryUnsetMedia|'
                 r'RegisterPluginDLL\w*|RegisterCodec|AkCallbackSerializer_AudioSourceChangeCallbackFunc\w*)$')


def main(sig, out):
    lines = []
    for l in open(sig, encoding='utf-8'):
        w = l.split()
        if len(w) < 3:
            continue
        name, args, ret = w[0], w[1], w[2]
        kind = None
        if name.startswith('CSharp_new_'):
            kind = 'blob'
        elif name.startswith('CSharp_delete_'):
            kind = 'free'
        elif name.endswith('_GetSizeOf'):
            kind = 'size'
        elif name.endswith('_SWIGUpcast'):
            kind = 'self'
        elif name.endswith('_get') and ret == 'p' and args.startswith('p') and not DATA_POINTER.search(name):
            kind = 'self'
        elif ONE.search(name) and ret == 'i':
            kind = 'one'
        if kind:
            lines.append(f'{name} {kind}')
    with open(out, 'w', newline='\n') as f:
        f.write('# made by make_stub_kinds.py: entry points whose stub does not return zero\n')
        f.write('\n'.join(sorted(lines)) + '\n')
    print(f'{out}: {len(lines)} entries')


main(*sys.argv[1:])
