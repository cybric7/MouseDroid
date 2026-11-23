"""Reader for Wwise SoundBank files (.bnk), bank version 154 (Wwise 2024.1).

Written for MouseDroid from public descriptions of the format (the field order
documented by the wwiser project, https://github.com/bnnm/wwiser, was the main
reference; no code of it or of Audiokinetic's is used). It reads the whole
bank into plain Python dicts and lists; bnkdump.py prints them, survey.py
counts them. The engine's C++ reader (tools/sound/engine) follows the same
layout.

Every HIRC item carries its size, so a wrong field shows at once: an item
whose reader does not end exactly at the item's end is kept with an 'error'
entry instead of being trusted.
"""
import struct

SUPPORTED = (154,)

HIRC_TYPES = {
    0x01: 'State', 0x02: 'Sound', 0x03: 'Action', 0x04: 'Event', 0x05: 'RanSeqCntr',
    0x06: 'SwitchCntr', 0x07: 'ActorMixer', 0x08: 'Bus', 0x09: 'LayerCntr',
    0x0a: 'MusicSegment', 0x0b: 'MusicTrack', 0x0c: 'MusicSwitchCntr', 0x0d: 'MusicRanSeqCntr',
    0x0e: 'Attenuation', 0x0f: 'DialogueEvent', 0x10: 'FxShareSet', 0x11: 'FxCustom',
    0x12: 'AuxBus', 0x13: 'LFOModulator', 0x14: 'EnvelopeModulator', 0x15: 'AudioDevice',
    0x16: 'TimeModulator',
}

# Node and bus properties (the "prop bundle" ids), version 154.
PROPS = ['Volume', 'Pitch', 'LPF', 'HPF', 'BusVolume', 'MakeUpGain', 'Priority', 'MuteRatio',
         'UserAuxSendVolume0', 'UserAuxSendVolume1', 'UserAuxSendVolume2', 'UserAuxSendVolume3',
         'GameAuxSendVolume', 'OutputBusVolume', 'OutputBusHPF', 'OutputBusLPF',
         'UserAuxSendLPF0', 'UserAuxSendLPF1', 'UserAuxSendLPF2', 'UserAuxSendLPF3',
         'UserAuxSendHPF0', 'UserAuxSendHPF1', 'UserAuxSendHPF2', 'UserAuxSendHPF3',
         'GameAuxSendLPF', 'GameAuxSendHPF', 'ReflectionBusVolume', 'HDRBusThreshold',
         'HDRBusRatio', 'HDRBusReleaseTime', 'HDRActiveRange', 'MidiTransposition',
         'MidiVelocityOffset', 'PlaybackSpeed', 'InitialDelay', 'Pan_X_2D', 'Pan_Y_2D', 'Pan_Z_2D',
         'Pan_X_3D', 'Pan_Y_3D', 'Pan_Z_3D', 'CenterPercent', 'TypeBlend', 'EnableAttenuation',
         'Cone_AttenuationOnOff', 'Cone_Attenuation', 'Cone_LPF', 'Cone_HPF', 'BypassFX',
         'BypassAllFX', 'Available_0', 'Available_1', 'Available_2', 'MaxNumInstances',
         'BypassAllMetadata', 'PlayMechanismSpecialTransitionsValue', 'AttenuationDistanceScaling',
         'PriorityDistanceOffset', 'DelayTime', 'TransitionTime', 'Probability', 'DialogueMode',
         'HDRBusGameParam', 'HDRBusGameParamMin', 'HDRBusGameParamMax', 'MidiTrackingRootNote',
         'MidiPlayOnNoteType', 'MidiKeyRangeMin', 'MidiKeyRangeMax', 'MidiVelocityRangeMin',
         'MidiVelocityRangeMax', 'MidiChannelMask', 'MidiTempoSource', 'MidiTargetNode', 'Loop',
         'AttenuationID']
# Properties whose 4 bytes are an integer, not a float.
INT_PROPS = {'Priority', 'MaxNumInstances', 'Loop', 'AttenuationID', 'MidiTargetNode', 'BypassFX',
             'BypassAllFX', 'BypassAllMetadata', 'DialogueMode', 'HDRBusGameParam',
             'MidiTrackingRootNote', 'MidiPlayOnNoteType', 'MidiKeyRangeMin', 'MidiKeyRangeMax',
             'MidiVelocityRangeMin', 'MidiVelocityRangeMax', 'MidiChannelMask', 'MidiTempoSource',
             'EnableAttenuation', 'Cone_AttenuationOnOff', 'MidiTransposition', 'MidiVelocityOffset'}

ACTIONS = {
    0x01: 'Stop', 0x02: 'Pause', 0x03: 'Resume', 0x04: 'Play', 0x06: 'Mute', 0x07: 'Unmute',
    0x08: 'SetPitch', 0x09: 'ResetPitch', 0x0a: 'SetVolume', 0x0b: 'ResetVolume',
    0x0c: 'SetBusVolume', 0x0d: 'ResetBusVolume', 0x0e: 'SetLPF', 0x0f: 'ResetLPF',
    0x10: 'UseState', 0x11: 'UnuseState', 0x12: 'SetState', 0x13: 'SetGameParameter',
    0x14: 'ResetGameParameter', 0x19: 'SetSwitch', 0x1a: 'Break', 0x1b: 'Trigger',
    0x1c: 'Break', 0x1d: 'Trigger', 0x1e: 'Seek', 0x1f: 'Release', 0x20: 'SetHPF',
    0x21: 'PlayEvent', 0x22: 'ResetPlaylist', 0x30: 'ResetHPF', 0x31: 'SetFX', 0x32: 'ResetSetFX',
    0x33: 'SetBypassFXSlot', 0x34: 'ResetBypassFXSlot', 0x35: 'SetBypassAllFX',
    0x36: 'ResetBypassAllFX', 0x37: 'ResetAllBypassFX', 0x40: 'NoOp',
}
# Low byte of the action type: what the action applies to.
ACTION_SCOPE = {0x00: '', 0x01: 'O', 0x02: 'target', 0x03: 'target, this game object', 0x04: 'all',
                0x05: 'all, this game object', 0x08: 'all except', 0x09: 'all except, this game object',
                0x11: 'event', 0x20: 'duck'}

CURVES = ['Log3', 'Sine', 'Log1', 'InvSCurve', 'Linear', 'SCurve', 'Exp1', 'SineRecip', 'Exp3', 'Constant']
SCALING = {0: 'None', 2: 'dB', 3: 'Log', 4: 'dBToLin'}
RTPC_TYPES = ['GameParameter', 'MIDIParameter', 'Switch', 'State', 'Modulator']
ACCUM = ['None', 'Exclusive', 'Additive', 'Multiply', 'Boolean', 'Maximum', 'Filter']
SYNC = ['Immediate', 'NextGrid', 'NextBar', 'NextBeat', 'NextMarker', 'NextUserMarker',
        'EntryMarker', 'ExitMarker', 'ExitNever', 'LastExitPosition']
STREAM = ['InBank', 'PrefetchStreaming', 'Streaming']
CODECS = {0x00010001: 'PCM', 0x00020001: 'ADPCM', 0x00040001: 'Vorbis', 0x00130001: 'Opus',
          0x00140001: 'OpusWem', 0x00150001: 'OpusWem', 0x00080001: 'External',
          0x00640002: 'Sine', 0x00650002: 'Silence', 0x00660002: 'ToneGenerator',
          0x01990002: 'MotionSource', 0x00940002: 'SynthOne', 0x00c80002: 'AudioInput'}
PLUGINS = dict(CODECS); PLUGINS.update({
    0x00690003: 'ParametricEQ', 0x006a0003: 'Delay', 0x006c0003: 'Compressor', 0x006d0003: 'Expander',
    0x006e0003: 'PeakLimiter', 0x00730003: 'MatrixReverb', 0x00760003: 'RoomVerb',
    0x007d0003: 'Flanger', 0x007e0003: 'GuitarDistortion', 0x007f0003: 'ConvolutionReverb',
    0x00810003: 'Meter', 0x00820003: 'TimeStretch', 0x00830003: 'Tremolo', 0x00840003: 'Recorder',
    0x00870003: 'StereoDelay', 0x00880003: 'PitchShifter', 0x008a0003: 'Harmonizer',
    0x008b0003: 'Gain', 0x00ab0003: 'Reflect', 0x00ae0007: 'SystemSink', 0x00b50007: 'NoOutputSink',
    0x00ba0003: 'MasteringSuite', 0x00be0003: '3DAudioBedMixer', 0x01fb0007: 'MotionSink',
    0x03840009: 'SystemOutputSettings'})
RS_TYPES = {0: 'ContinuousSequence', 1: 'StepSequence', 2: 'ContinuousRandom', 3: 'StepRandom',
            0xffffffff: 'None'}
TRANSITION_MODES = ['Disabled', 'CrossFadeAmp', 'CrossFadePower', 'Delay', 'SampleAccurate', 'TriggerRate']
TRACK_TYPES = ['Normal', 'Random', 'Sequence', 'Switch']
CLIP_AUTOMATION = ['Volume', 'LPF', 'HPF', 'FadeIn', 'FadeOut']
BUILTIN_PARAMS = ['None', 'Distance', 'Azimuth', 'Elevation', 'EmitterCone', 'Obstruction', 'Occlusion',
                  'ListenerCone', 'Diffraction', 'TransmissionLoss']


def name_of(table, i):
    if isinstance(table, dict):
        return table.get(i, f'?{i:#x}')
    return table[i] if 0 <= i < len(table) else f'?{i}'


def fnv1(name):
    """Wwise's id of a name: 32-bit FNV-1 of the lower-case name."""
    h = 2166136261
    for c in name.lower().encode('utf-8'):
        h = (h * 16777619) & 0xffffffff
        h ^= c
    return h


class R:
    """A cursor over bytes, little endian."""
    def __init__(self, data, pos=0, end=None):
        self.d, self.p, self.end = data, pos, len(data) if end is None else end

    def _u(self, fmt, n):
        if self.p + n > self.end:
            raise EOFError(f'read past the end at {self.p:#x}')
        v = struct.unpack_from(fmt, self.d, self.p)[0]
        self.p += n
        return v

    def u8(self): return self._u('<B', 1)
    def s8(self): return self._u('<b', 1)
    def u16(self): return self._u('<H', 2)
    def s16(self): return self._u('<h', 2)
    def u32(self): return self._u('<I', 4)
    def s32(self): return self._u('<i', 4)
    def f32(self): return self._u('<f', 4)
    def f64(self): return self._u('<d', 8)

    def var(self):
        """Variable-length unsigned: 7 bits per byte, high bit = more follows."""
        c = self.u8(); v = c & 0x7f
        while c & 0x80:
            c = self.u8(); v = (v << 7) | (c & 0x7f)
        return v

    def raw(self, n):
        if self.p + n > self.end:
            raise EOFError(f'read past the end at {self.p:#x}')
        b = self.d[self.p:self.p + n]; self.p += n
        return b

    def stz(self):
        e = self.d.index(b'\0', self.p)
        s = self.d[self.p:e].decode('utf-8', 'replace'); self.p = e + 1
        return s

    def ids(self, n): return [self.u32() for _ in range(n)]


# ---------------------------------------------------------------- shared pieces
def curve(r, n):
    return [(r.f32(), r.f32(), name_of(CURVES, r.u32())) for _ in range(n)]


def props(r):
    n = r.u8(); ids = [r.u8() for _ in range(n)]; out = {}
    for i in ids:
        k = name_of(PROPS, i)
        out[k] = r.u32() if k in INT_PROPS else r.f32()
    return out


def ranged(r):
    n = r.u8(); ids = [r.u8() for _ in range(n)]; out = {}
    for i in ids:
        k = name_of(PROPS, i)
        out[k] = (r.u32(), r.u32()) if k in INT_PROPS else (r.f32(), r.f32())
    return out


def rtpcs(r, table=PROPS):
    out = []
    for _ in range(r.u16()):
        e = {'rtpc': r.u32(), 'type': name_of(RTPC_TYPES, r.u8()), 'accum': name_of(ACCUM, r.u8())}
        e['param'] = r.var()
        e['paramName'] = name_of(table, e['param']) if table else str(e['param'])
        e['curveId'] = r.u32(); e['scaling'] = name_of(SCALING, r.u8())
        e['points'] = curve(r, r.u16())
        out.append(e)
    return out


def state_chunk(r):
    out = {'props': [], 'groups': []}
    for _ in range(r.var()):
        p = r.var()
        out['props'].append({'param': p, 'paramName': name_of(PROPS, p), 'accum': name_of(ACCUM, r.u8()), 'inDb': r.u8()})
    for _ in range(r.var()):
        g = {'group': r.u32(), 'sync': name_of(SYNC, r.u8()), 'states': []}
        for _ in range(r.var()):
            sid = r.u32(); n = r.u16(); pid = [r.u16() for _ in range(n)]
            g['states'].append({'state': sid, 'values': {name_of(PROPS, p): r.f32() for p in pid}})
        out['groups'].append(g)
    return out


def fx_list(r, with_override):
    out = {}
    if with_override:
        out['overrideParent'] = r.u8()
    n = r.u8(); out['fx'] = []
    if n:
        out['bypassAll'] = r.u8()
        for _ in range(n):
            e = {'slot': r.u8(), 'id': r.u32()}; b = r.u8()
            e['bypass'] = b & 1; e['shareSet'] = (b >> 1) & 1
            out['fx'].append(e)
    return out


def metadata(r, with_override):
    out = {}
    if with_override:
        out['overrideParent'] = r.u8()
    out['fx'] = [{'slot': r.u8(), 'id': r.u32(), 'shareSet': r.u8()} for _ in range(r.u8())]
    return out


def positioning(r):
    b = r.u8()
    out = {'bits': b, 'overrideParent': b & 1}
    if not b & 1:
        return out
    out['listenerRelativeRouting'] = (b >> 1) & 1
    out['panner'] = ['DirectSpeakerAssignment', 'BalanceFadeHeight', 'SteeringPanner', '?3'][(b >> 2) & 3]
    out['position3D'] = ['Emitter', 'EmitterWithAutomation', 'ListenerWithAutomation', '?3'][(b >> 5) & 3]
    if (b >> 1) & 1:
        b3 = r.u8()
        out['bits3d'] = b3
        out['spatialization'] = ['None', 'PositionOnly', 'PositionAndOrientation', '?3'][b3 & 3]
        out['enableAttenuation'] = (b3 >> 3) & 1
        out['holdEmitterPosAndOrient'] = (b3 >> 4) & 1
        out['holdListenerOrient'] = (b3 >> 5) & 1
        out['automationLoop'] = (b3 >> 6) & 1
        out['enableDiffraction'] = (b3 >> 7) & 1
        if (b >> 5) & 3:
            out['pathMode'] = r.u8(); out['transitionTime'] = r.s32()
            out['vertices'] = [(r.f32(), r.f32(), r.f32(), r.s32()) for _ in range(r.u32())]
            n = r.u32()
            out['paths'] = [(r.u32(), r.u32()) for _ in range(n)]
            out['ranges'] = [(r.f32(), r.f32(), r.f32()) for _ in range(n)]
    return out


def aux(r):
    b = r.u8()
    out = {'bits': b, 'overrideUserAux': (b >> 2) & 1, 'overrideReflections': (b >> 4) & 1}
    if (b >> 3) & 1:
        out['aux'] = r.ids(4)
    out['reflectionsAuxBus'] = r.u32()
    return out


def adv_settings(r):
    b = r.u8()
    out = {'killNewest': b & 1, 'useVirtualBehavior': (b >> 1) & 1, 'ignoreParentMaxNumInst': (b >> 3) & 1,
           'virtualVoicesOverrideParent': (b >> 4) & 1,
           'virtualQueueBehavior': name_of(['FromBeginning', 'FromElapsedTime', 'Resume'], r.u8()),
           'maxNumInstances': r.u16(),
           'belowThreshold': name_of(['ContinueToPlay', 'KillVoice', 'SetAsVirtualVoice', 'KillIfOneShotElseVirtual'], r.u8())}
    b = r.u8()
    out.update(overrideHdrEnvelope=b & 1, overrideAnalysis=(b >> 1) & 1, normalizeLoudness=(b >> 2) & 1,
               enableEnvelope=(b >> 3) & 1)
    return out


def node_base(r):
    o = {'fx': fx_list(r, True), 'metadata': metadata(r, True), 'bus': r.u32(), 'parent': r.u32()}
    b = r.u8()
    o['priorityOverrideParent'] = b & 1; o['priorityApplyDistFactor'] = (b >> 1) & 1; o['midiBits'] = b >> 2
    o['props'] = props(r); o['ranges'] = ranged(r)
    o['positioning'] = positioning(r); o['aux'] = aux(r); o['adv'] = adv_settings(r)
    o['states'] = state_chunk(r); o['rtpc'] = rtpcs(r)
    return o


def children(r): return r.ids(r.u32())


def source(r):
    o = {'plugin': r.u32()}
    o['codec'] = name_of(PLUGINS, o['plugin'])
    o['stream'] = name_of(STREAM, r.u8())
    o['sourceId'] = r.u32(); o['cacheId'] = r.u32(); o['inMemorySize'] = r.u32()
    b = r.u8()
    o['languageSpecific'] = b & 1; o['prefetch'] = (b >> 1) & 1; o['nonCachable'] = (b >> 3) & 1
    o['hasSource'] = (b >> 7) & 1
    if o['plugin'] & 0xf == 2:
        o['pluginParams'] = r.raw(r.u32())
    return o


# ---------------------------------------------------------------- HIRC items
def h_state(r):
    n = r.u16(); pid = [r.u16() for _ in range(n)]
    return {'values': {name_of(PROPS, p): r.f32() for p in pid}}


def h_sound(r): return {'source': source(r), 'base': node_base(r)}


def excepts(r): return [{'id': r.u32(), 'isBus': r.u8()} for _ in range(r.var())]


def h_action(r):
    t = r.u16()
    kind = ACTIONS.get(t >> 8, f'?{t:#06x}')
    o = {'actionType': t, 'action': kind, 'scope': ACTION_SCOPE.get(t & 0xff, f'?{t & 0xff:#x}'),
         'target': r.u32(), 'targetIsBus': r.u8() & 1, 'props': props(r), 'ranges': ranged(r)}
    k = t >> 8
    if k in (0x01, 0x02, 0x03, 0x22):                      # stop, pause, resume, reset playlist
        o['fadeCurve'] = name_of(CURVES, r.u8() & 0x1f)
        if k != 0x22:
            o['flags'] = r.u8()
        o['except'] = excepts(r)
    elif k == 0x04:                                        # play
        o['fadeCurve'] = name_of(CURVES, r.u8() & 0x1f); o['bank'] = r.u32(); o['bankType'] = r.u32()
    elif k in (0x06, 0x07):                                # mute
        o['fadeCurve'] = name_of(CURVES, r.u8() & 0x1f); o['except'] = excepts(r)
    elif k in (0x08, 0x09, 0x0a, 0x0b, 0x0c, 0x0d, 0x0e, 0x0f, 0x20, 0x30):   # set/reset a property
        o['fadeCurve'] = name_of(CURVES, r.u8() & 0x1f)
        o['valueMeaning'] = name_of(['Default', 'Independent', 'Offset'], r.u8())
        o['value'] = (r.f32(), r.f32(), r.f32()); o['except'] = excepts(r)
    elif k == 0x12:
        o['stateGroup'] = r.u32(); o['state'] = r.u32()
    elif k in (0x13, 0x14):                                # game parameter
        o['fadeCurve'] = name_of(CURVES, r.u8() & 0x1f); o['bypassTransition'] = r.u8()
        o['valueMeaning'] = name_of(['Default', 'Independent', 'Offset'], r.u8())
        o['value'] = (r.f32(), r.f32(), r.f32()); o['except'] = excepts(r)
    elif k == 0x19:
        o['switchGroup'] = r.u32(); o['switch'] = r.u32()
    elif k == 0x1e:                                        # seek
        o['relativeToDuration'] = r.u8(); o['value'] = (r.f32(), r.f32(), r.f32())
        o['snapToMarker'] = r.u8(); o['except'] = excepts(r)
    elif k in (0x31, 0x32):
        o['isAudioDevice'] = r.u8(); o['slot'] = r.u8(); o['fx'] = r.u32(); o['shared'] = r.u8()
        o['except'] = excepts(r)
    elif k in (0x33, 0x34, 0x35, 0x36, 0x37):
        o['bypass'] = r.u8(); o['slot'] = r.u8(); o['except'] = excepts(r)
    return o


def h_event(r): return {'actions': r.ids(r.var())}


def h_ranseq(r):
    o = {'base': node_base(r), 'loop': r.u16(), 'loopMin': r.u16(), 'loopMax': r.u16(),
         'transitionTime': r.f32(), 'transitionTimeMin': r.f32(), 'transitionTimeMax': r.f32(),
         'avoidRepeatCount': r.u16(), 'transitionMode': name_of(TRANSITION_MODES, r.u8()),
         'randomMode': name_of(['Normal', 'Shuffle'], r.u8()), 'mode': name_of(['Random', 'Sequence'], r.u8())}
    b = r.u8()
    o.update(usingWeight=b & 1, resetPlaylistAtEachPlay=(b >> 1) & 1, restartBackward=(b >> 2) & 1,
             continuous=(b >> 3) & 1, isGlobal=(b >> 4) & 1)
    o['children'] = children(r)
    o['playlist'] = [(r.u32(), r.s32()) for _ in range(r.u16())]
    return o


def h_switch(r):
    o = {'base': node_base(r), 'groupType': name_of(['Switch', 'State'], r.u8()), 'group': r.u32(),
         'default': r.u32(), 'continuousValidation': r.u8(), 'children': children(r)}
    o['switches'] = [{'switch': r.u32(), 'nodes': r.ids(r.u32())} for _ in range(r.u32())]
    o['params'] = []
    for _ in range(r.u32()):
        e = {'node': r.u32()}; b = r.u8()
        e.update(firstOnly=b & 1, continuePlayback=(b >> 1) & 1, fadeOut=r.s32(), fadeIn=r.s32())
        o['params'].append(e)
    return o


def h_actormixer(r): return {'base': node_base(r), 'children': children(r)}


def bus_body(r):
    o = {'parent': r.u32()}
    if o['parent'] == 0:
        o['device'] = r.u32()
    o['props'] = props(r); o['positioning'] = positioning(r); o['aux'] = aux(r)
    b = r.u8()
    o.update(killNewest=b & 1, useVirtualBehavior=(b >> 1) & 1, maxNumInstIgnoreParent=(b >> 2) & 1,
             isBackgroundMusic=(b >> 3) & 1, maxNumInstances=r.u16())
    c = r.u32()
    o['channels'] = c & 0xff; o['channelConfigType'] = (c >> 8) & 0xf; o['channelMask'] = c >> 12
    b = r.u8(); o['isHdr'] = b & 1; o['hdrReleaseExponential'] = (b >> 1) & 1
    o['recoveryTime'] = r.s32(); o['maxDuckVolume'] = r.f32()
    o['ducks'] = [{'bus': r.u32(), 'volume': r.f32(), 'fadeOut': r.s32(), 'fadeIn': r.s32(),
                   'curve': name_of(CURVES, r.u8()), 'prop': name_of(PROPS, r.u8())} for _ in range(r.u32())]
    o['fx'] = fx_list(r, False); o['metadata'] = metadata(r, False)
    o['rtpc'] = rtpcs(r); o['states'] = state_chunk(r)
    return o


def h_layer(r):
    o = {'base': node_base(r), 'children': children(r), 'layers': []}
    for _ in range(r.u32()):
        l = {'id': r.u32(), 'rtpc': rtpcs(r), 'crossfadeRtpc': r.u32(), 'crossfadeRtpcType': name_of(RTPC_TYPES, r.u8()),
             'assoc': []}
        for _ in range(r.u32()):
            l['assoc'].append({'child': r.u32(), 'points': curve(r, r.u32())})
        o['layers'].append(l)
    o['continuousValidation'] = r.u8()
    return o


def music_node(r):
    o = {'flags': r.u8(), 'base': node_base(r), 'children': children(r),
         'gridPeriod': r.f64(), 'gridOffset': r.f64(), 'tempo': r.f32(), 'timeSigBeats': r.u8(),
         'timeSigBeatValue': r.u8(), 'overrideMeter': r.u8()}
    o['stingers'] = [{'trigger': r.u32(), 'segment': r.u32(), 'syncPlayAt': name_of(SYNC, r.u32()),
                      'cueFilter': r.u32(), 'dontRepeatTime': r.s32(), 'segmentLookAhead': r.u32()}
                     for _ in range(r.u32())]
    return o


def h_segment(r):
    o = music_node(r); o['duration'] = r.f64()
    o['markers'] = [{'id': r.u32(), 'position': r.f64(), 'name': r.stz()} for _ in range(r.u32())]
    return o


def fade(r): return {'time': r.s32(), 'curve': name_of(CURVES, r.u32()), 'offset': r.s32()}


def h_track(r):
    o = {'sources': [source(r) for _ in range(r.u32())], 'flags': r.u8(), 'playlist': []}
    n = r.u32()
    if n:
        for _ in range(n):
            o['playlist'].append({'track': r.u32(), 'sourceId': r.u32(), 'cacheId': r.u32(), 'event': r.u32(),
                                  'playAt': r.f64(), 'beginTrim': r.f64(), 'endTrim': r.f64(),
                                  'srcDuration': r.f64()})
        o['numSubTracks'] = r.u32()
    o['clipAutomation'] = [{'clip': r.u32(), 'type': name_of(CLIP_AUTOMATION, r.u32()), 'points': curve(r, r.u32())}
                           for _ in range(r.u32())]
    o['base'] = node_base(r)
    t = r.u8(); o['trackType'] = name_of(TRACK_TYPES, t)
    if t == 3:
        o['switchGroupType'] = name_of(['Switch', 'State'], r.u8()); o['switchGroup'] = r.u32()
        o['defaultSwitch'] = r.u32(); o['switchAssoc'] = r.ids(r.u32())
        o['transition'] = {'src': fade(r), 'sync': name_of(SYNC, r.u32()), 'cueFilter': r.u32(), 'dst': fade(r)}
    o['lookAheadTime'] = r.s32()
    return o


def trans_node(r):
    o = music_node(r); o['rules'] = []
    for _ in range(r.u32()):
        e = {'src': r.ids(r.u32()), 'dst': r.ids(r.u32())}
        e['srcRule'] = dict(fade(r), sync=name_of(SYNC, r.u32()), cueFilter=r.u32(), playPostExit=r.u8())
        e['dstRule'] = dict(fade(r), cueFilter=r.u32(), jumpTo=r.u32(), jumpToType=r.u16(),
                            entryType=r.u16(), playPreEntry=r.u8(), matchSourceCueName=r.u8())
        if r.u8():
            e['transitionObject'] = {'segment': r.u32(), 'fadeIn': fade(r), 'fadeOut': fade(r),
                                     'playPreEntry': r.u8(), 'playPostExit': r.u8()}
        o['rules'].append(e)
    return o


def decision_tree(r, size, depth):
    """The tree is an array of 12-byte nodes; a node's children are a run in the same array."""
    start = r.p; n = size // 12
    raw = [struct.unpack_from('<IIHH', r.d, start + 12 * i) for i in range(n)]
    r.p = start + size

    def build(i, level):
        key, v, weight, prob = raw[i]
        node = {'key': key, 'weight': weight, 'probability': prob}
        idx, cnt = v & 0xffff, v >> 16
        if level == depth or idx >= n or idx + cnt > n or cnt == 0 and v != 0:
            node['node'] = v
        else:
            node['children'] = [build(j, level + 1) for j in range(idx, idx + cnt)]
        return node
    return build(0, 0) if n else None


def tree_args(r, depth):
    groups = r.ids(depth)
    return [{'group': g, 'type': name_of(['Switch', 'State'], r.u8())} for g in groups]


def h_musicswitch(r):
    o = trans_node(r); o['continuePlayback'] = r.u8()
    depth = r.u32(); o['arguments'] = tree_args(r, depth)
    size = r.u32(); o['mode'] = name_of(['BestMatch', 'Weighted'], r.u8())
    o['tree'] = decision_tree(r, size, depth)
    return o


def playlist_items(r, n):
    out = []
    for _ in range(n):
        e = {'segment': r.u32(), 'itemId': r.u32()}
        c = r.u32()
        e.update(type=name_of(RS_TYPES, r.u32()), loop=r.s16(), loopMin=r.s16(), loopMax=r.s16(),
                 weight=r.u32(), avoidRepeatCount=r.u16(), usingWeight=r.u8(), shuffle=r.u8())
        e['children'] = playlist_items(r, c)
        out.append(e)
    return out


def h_musicranseq(r):
    o = trans_node(r); o['numPlaylistItems'] = r.u32(); o['playlist'] = playlist_items(r, 1)
    return o


def h_attenuation(r):
    o = {'heightSpread': r.u8(), 'cone': None}
    if r.u8() & 1:
        o['cone'] = {'insideDegrees': r.f32(), 'outsideDegrees': r.f32(), 'outsideVolume': r.f32(),
                     'loPass': r.f32(), 'hiPass': r.f32()}
    o['curveToUse'] = [r.s8() for _ in range(19)]
    o['curves'] = [{'scaling': name_of(SCALING, r.u8()), 'points': curve(r, r.u16())} for _ in range(r.u8())]
    o['rtpc'] = rtpcs(r, None)
    return o


def h_dialogue(r):
    o = {'probability': r.u8()}
    depth = r.u32(); o['arguments'] = tree_args(r, depth)
    size = r.u32(); o['mode'] = name_of(['BestMatch', 'Weighted'], r.u8())
    o['tree'] = decision_tree(r, size, depth); o['props'] = props(r); o['ranges'] = ranged(r)
    return o


def fx_base(r):
    o = {'plugin': r.u32()}
    o['pluginName'] = name_of(PLUGINS, o['plugin'])
    if o['plugin'] not in (0, 0xffffffff):
        o['params'] = r.raw(r.u32())
    o['media'] = [{'index': r.u8(), 'sourceId': r.u32()} for _ in range(r.u8())]
    o['rtpc'] = rtpcs(r, None); o['states'] = state_chunk(r)
    o['values'] = [{'param': r.var(), 'accum': name_of(ACCUM, r.u8()), 'value': r.f32()} for _ in range(r.u16())]
    return o


def h_audiodevice(r):
    o = fx_base(r); o['fx'] = fx_list(r, False)
    return o


def h_modulator(r):
    n = r.u8(); ids = [r.u8() for _ in range(n)]
    o = {'props': {i: r.raw(4).hex() for i in ids}}
    n = r.u8(); ids = [r.u8() for _ in range(n)]
    o['ranges'] = {i: r.raw(8).hex() for i in ids}
    o['rtpc'] = rtpcs(r, None)
    return o


READERS = {0x01: h_state, 0x02: h_sound, 0x03: h_action, 0x04: h_event, 0x05: h_ranseq, 0x06: h_switch,
           0x07: h_actormixer, 0x08: bus_body, 0x09: h_layer, 0x0a: h_segment, 0x0b: h_track,
           0x0c: h_musicswitch, 0x0d: h_musicranseq, 0x0e: h_attenuation, 0x0f: h_dialogue,
           0x10: fx_base, 0x11: fx_base, 0x12: bus_body, 0x13: h_modulator, 0x14: h_modulator,
           0x15: h_audiodevice, 0x16: h_modulator}


def read_hirc(data, pos, end):
    r = R(data, pos, end); items = []
    for _ in range(r.u32()):
        t = r.u8(); size = r.u32(); start = r.p
        item = {'type': HIRC_TYPES.get(t, f'?{t:#x}'), 'offset': start - 5, 'size': size}
        sub = R(data, start, start + size)
        try:
            item['id'] = sub.u32()
            reader = READERS.get(t)
            if reader is None:
                item['error'] = 'unknown item type'
            else:
                item.update(reader(sub))
                if sub.p != sub.end:
                    item['error'] = f'{sub.end - sub.p} bytes left unread'
        except (EOFError, struct.error, ValueError, IndexError) as e:
            item['error'] = f'{type(e).__name__}: {e}'
        items.append(item)
        r.p = start + size
    return items


# ---------------------------------------------------------------- other chunks
def read_stmg(r):
    o = {'filterBehavior': r.u16(), 'volumeThreshold': r.f32(), 'maxVoices': r.u16(), 'maxVirtualVoices': r.u16(),
         'stateGroups': [], 'switchGroups': [], 'gameParameters': [], 'acousticTextures': []}
    for _ in range(r.u32()):
        g = {'id': r.u32(), 'defaultTransitionTime': r.u32()}
        g['transitions'] = [{'from': r.u32(), 'to': r.u32(), 'time': r.u32()} for _ in range(r.u32())]
        o['stateGroups'].append(g)
    for _ in range(r.u32()):
        g = {'id': r.u32(), 'rtpc': r.u32(), 'rtpcType': name_of(RTPC_TYPES, r.u8())}
        g['points'] = curve(r, r.u32())
        o['switchGroups'].append(g)
    for _ in range(r.u32()):
        o['gameParameters'].append({'id': r.u32(), 'default': r.f32(),
                                    'ramp': name_of(['None', 'SlewRate', 'FilteringOverTime'], r.u32()),
                                    'rampUp': r.f32(), 'rampDown': r.f32(),
                                    'builtIn': name_of(BUILTIN_PARAMS, r.u8())})
    for _ in range(r.u32()):
        o['acousticTextures'].append({'id': r.u32(), 'absorption': [r.f32() for _ in range(5)], 'scattering': r.f32()})
    return o


def read_envs(r):
    o = {}
    for x in ('Obstruction', 'Occlusion', 'Diffraction', 'Transmission'):
        for y in ('Volume', 'LPF', 'HPF'):
            o[f'{x}.{y}'] = {'enabled': r.u8(), 'scaling': name_of(SCALING, r.u8()), 'points': curve(r, r.u16())}
    return o


def read_bank(data, with_data=False):
    """-> dict of the bank's chunks. DATA is kept as (offset, size) unless with_data."""
    bank = {'chunks': [], 'errors': []}
    r = R(data)
    while r.p + 8 <= r.end:
        tag = r.raw(4).decode('latin-1'); size = r.u32(); start = r.p
        bank['chunks'].append((tag, start, size))
        c = R(data, start, start + size)
        try:
            if tag == 'BKHD':
                h = {'version': c.u32(), 'id': c.u32(), 'language': c.u32()}
                v = c.u32(); h['alignment'] = v & 0xffff; h['deviceAllocated'] = v >> 16
                h['project'] = c.u32(); h['bankType'] = c.u32(); h['hash'] = c.raw(16).hex()
                bank['header'] = h
                if h['version'] not in SUPPORTED:
                    bank['errors'].append(f'bank version {h["version"]} is not supported (154 is)')
                    return bank
            elif tag == 'DIDX':
                bank['media'] = [{'id': c.u32(), 'offset': c.u32(), 'size': c.u32()} for _ in range(size // 12)]
            elif tag == 'DATA':
                bank['data'] = (start, size)
                if with_data:
                    bank['dataBytes'] = data[start:start + size]
            elif tag == 'HIRC':
                bank['hirc'] = read_hirc(data, start, start + size)
            elif tag == 'STMG':
                bank['settings'] = read_stmg(c)
            elif tag == 'ENVS':
                bank['environment'] = read_envs(c)
            elif tag == 'STID':
                c.u32()
                bank['names'] = {c.u32(): c.raw(c.u8()).decode('utf-8', 'replace') for _ in range(c.u32())}
            elif tag == 'INIT':
                bank['plugins'] = [{'plugin': c.u32(), 'dll': c.stz()} for _ in range(c.u32())]
            elif tag == 'PLAT':
                bank['platform'] = c.stz()
            else:
                bank['errors'].append(f'unknown chunk {tag!r}')
            if tag in ('STMG', 'ENVS', 'STID', 'INIT') and c.p != c.end:
                bank['errors'].append(f'{tag}: {c.end - c.p} bytes left unread')
        except (EOFError, struct.error, ValueError) as e:
            bank['errors'].append(f'{tag}: {type(e).__name__}: {e}')
        r.p = start + size
    for it in bank.get('hirc', []):
        if 'error' in it:
            bank['errors'].append(f'HIRC {it["type"]} {it.get("id")} at {it["offset"]:#x}: {it["error"]}')
    return bank


def load(path, with_data=False):
    with open(path, 'rb') as f:
        return read_bank(f.read(), with_data)
