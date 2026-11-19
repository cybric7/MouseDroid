// MousePatcher -- rewrites game code that cannot work on Android, before IL2CPP.
//
// Rules live in patches.txt, one per line, whitespace separated:
//
//   <assembly> <Namespace.Type> <method> <action>
//       action: void | int:<n> | bool:true|false | str:<text>   -- the whole body becomes `return ...;`
//
//       action: null                                 -- `return null;`
//       action: forward:<method>                     -- the body calls a static method of the same
//                                                       type with the same parameters
//       action: prepend:<assembly>|<Type::method>    -- the body is kept; it first calls a static
//                                                       void method of our own assembly
//       action: call:<assembly>|<Type::method>|<arg>,<arg>...
//                                                    -- the body becomes a call to a static method of
//                                                       our own assembly, returning what it returns.
//                                                       <arg> is `this`, `argN` (N from 1), or either
//                                                       followed by .field / .Property steps, e.g.
//                                                       this._dependencies.ZoomSenstivityMultiplier
//
//   <assembly> <Namespace.Type> <method> binding <old> <new>[,<extra>...]
//       the AddBinding("<old>") statement in the method binds <new> instead, and is
//       cloned once per <extra> path (used to split a catch-all binding that
//       resolves to more controls than InputSystem can hold).
//
//   * pinvoke <assembly> <map file>
//       [DllImport] entry points of the assembly are renamed by the map (lines
//       `<old> <new>`, `-` = keep), and wide-string parameters of every mapped
//       import become narrow strings (see tools/wwise/pinvoke_map.py).
//
//   * redirect <Type::method> <assembly> <Type::method>
//       every call to the first method, in every assembly, calls the second
//       (a static method in our own assembly) instead.
//       If the second has overloads, each call takes the one with its own
//       parameter types.
//
// Every rule must apply at least once (a `redirect` rule anywhere, the others
// exactly once); anything else stops the build, because a patch that silently
// stopped applying is worse than none.
using Mono.Cecil;
using Mono.Cecil.Cil;

if (args.Length < 2) { Console.Error.WriteLine("usage: MousePatcher <asm dir> <patches.txt>"); return 2; }
var dir = args[0];
var resolver = new DefaultAssemblyResolver();
resolver.AddSearchDirectory(dir);
var rp = new ReaderParameters { AssemblyResolver = resolver, InMemory = true };
var rules = File.ReadAllLines(args[1])
    .Select(l => l.Split('#')[0].Trim()).Where(l => l.Length > 0)
    .Select(l => l.Split((char[]?)null, StringSplitOptions.RemoveEmptyEntries)).ToList();
int failed = 0;
var loaded = new Dictionary<string, AssemblyDefinition>(StringComparer.OrdinalIgnoreCase);
var dirty = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
AssemblyDefinition Load(string name)
{
    if (!loaded.TryGetValue(name, out var a)) loaded[name] = a = AssemblyDefinition.ReadAssembly(Path.Combine(dir, name), rp);
    return a;
}

// ── method-level rules ─────────────────────────────────────────────────────
foreach (var r in rules.Where(r => r[0] != "*"))
{
    var asm = Load(r[0]);
    var type = asm.MainModule.GetType(r[1]);
    var methods = type?.Methods.Where(m => m.Name == r[2] && m.HasBody).ToList() ?? new();
    if (methods.Count != 1) { Console.Error.WriteLine($"  x {r[0]} {r[1]}::{r[2]}: {methods.Count} matches"); failed++; continue; }
    var m = methods[0];
    var il = m.Body.GetILProcessor();
    var act = r[3];
    if (act == "binding")
    {
        var ins = m.Body.Instructions;
        var at = ins.FirstOrDefault(i => i.OpCode == OpCodes.Ldstr && (string)i.Operand == r[4]);
        if (at == null) { Console.Error.WriteLine($"  x {m.FullName}: no ldstr \"{r[4]}\""); failed++; continue; }
        // The statement: from the instance load before the string to the `pop` of AddBinding's result.
        // Shape: ldarg.0; ldfld <action>; ldstr <path>; ldnull x3; call AddBinding; pop
        int s = ins.IndexOf(at), e = s;
        if (s < 2 || ins[s - 1].OpCode != OpCodes.Ldfld || ins[s - 2].OpCode != OpCodes.Ldarg_0)
        { Console.Error.WriteLine($"  x {m.FullName}: \"{r[4]}\" is not `field.AddBinding(...)`"); failed++; continue; }
        s -= 2;
        while (e < ins.Count && ins[e].OpCode != OpCodes.Pop) e++;
        var stmt = ins.Skip(s).Take(e - s + 1).ToList();
        var paths = r[5].Split(',');
        at.Operand = paths[0];
        var after = ins[e];
        foreach (var p in paths.Skip(1))
        {
            foreach (var x in stmt)
            {
                var c = x == at ? il.Create(OpCodes.Ldstr, p) : CloneInstruction(il, x);
                il.InsertAfter(after, c); after = c;
            }
        }
        Console.WriteLine($"  + {m.FullName}: \"{r[4]}\" -> {string.Join(" + ", paths)}");
    }
    else if (act.StartsWith("prepend:"))
    {
        var p = act[8..].Split('|');
        var to = Load(p[0]).MainModule.GetType(p[1].Split("::")[0])?.Methods.FirstOrDefault(x => x.Name == p[1].Split("::")[1]);
        if (to == null) { Console.Error.WriteLine($"  x prepend target {p[1]} not found"); failed++; continue; }
        il.InsertBefore(m.Body.Instructions[0], il.Create(OpCodes.Call, asm.MainModule.ImportReference(to)));
        Console.WriteLine($"  + {m.FullName}: first calls {p[1]}");
    }
    else if (act.StartsWith("call:"))
    {
        var p = act[5..].Split('|');
        var to = Load(p[0]).MainModule.GetType(p[1].Split("::")[0])?.Methods.FirstOrDefault(x => x.Name == p[1].Split("::")[1]);
        if (to == null) { Console.Error.WriteLine($"  x call target {p[1]} not found"); failed++; continue; }
        var code = new List<Instruction>();
        string? bad = null; int nargs = 0;
        foreach (var spec in p.Length > 2 ? p[2].Split(',') : Array.Empty<string>())
        {
            nargs++;
            var steps = spec.Split('.');
            TypeReference? cur;
            if (steps[0] == "this" && !m.IsStatic) { code.Add(il.Create(OpCodes.Ldarg_0)); cur = type; }
            else if (steps[0].StartsWith("arg") && int.TryParse(steps[0][3..], out var n) && n >= 1 && n <= m.Parameters.Count)
            { code.Add(il.Create(OpCodes.Ldarg, m.Parameters[n - 1])); cur = m.Parameters[n - 1].ParameterType; }
            else { bad = spec; break; }
            foreach (var step in steps.Skip(1))
            {
                var td = cur?.Resolve();
                var fd = td?.Fields.FirstOrDefault(x => x.Name == step);
                var gd = td?.Properties.FirstOrDefault(x => x.Name == step)?.GetMethod;
                if (fd != null) { code.Add(il.Create(OpCodes.Ldfld, asm.MainModule.ImportReference(fd))); cur = fd.FieldType; }
                else if (gd != null) { code.Add(il.Create(OpCodes.Callvirt, asm.MainModule.ImportReference(gd))); cur = gd.ReturnType; }
                else { bad = spec; break; }
            }
            if (bad != null) break;
        }
        if (bad != null) { Console.Error.WriteLine($"  x {m.FullName}: cannot load argument {bad}"); failed++; continue; }
        if (nargs != to.Parameters.Count || to.ReturnType.FullName != m.ReturnType.FullName)
        { Console.Error.WriteLine($"  x {m.FullName}: {p[1]} does not take {nargs} argument(s) and return {m.ReturnType.Name}"); failed++; continue; }
        m.Body.Instructions.Clear(); m.Body.ExceptionHandlers.Clear(); m.Body.Variables.Clear();
        foreach (var c in code) il.Append(c);
        il.Append(il.Create(OpCodes.Call, asm.MainModule.ImportReference(to))); il.Append(il.Create(OpCodes.Ret));
        Console.WriteLine($"  + {m.FullName} -> {p[1]}({(p.Length > 2 ? p[2] : "")})");
    }
    else if (act.StartsWith("forward:"))
    {
        var to = type!.Methods.FirstOrDefault(x => x.Name == act[8..] && x.IsStatic && x.Parameters.Count == m.Parameters.Count);
        if (to == null || !m.IsStatic) { Console.Error.WriteLine($"  x forward target {act[8..]} not found"); failed++; continue; }
        m.Body.Instructions.Clear(); m.Body.ExceptionHandlers.Clear(); m.Body.Variables.Clear();
        foreach (var prm in m.Parameters) il.Append(il.Create(OpCodes.Ldarg, prm));
        il.Append(il.Create(OpCodes.Call, to)); il.Append(il.Create(OpCodes.Ret));
        Console.WriteLine($"  + {m.FullName} -> {to.Name}");
    }
    else
    {
        m.Body.Instructions.Clear(); m.Body.ExceptionHandlers.Clear(); m.Body.Variables.Clear();
        if (act == "void") { }
        else if (act == "null") il.Append(il.Create(OpCodes.Ldnull));
        else if (act.StartsWith("int:")) il.Append(il.Create(OpCodes.Ldc_I4, int.Parse(act[4..])));
        else if (act == "bool:true") il.Append(il.Create(OpCodes.Ldc_I4_1));
        else if (act == "bool:false") il.Append(il.Create(OpCodes.Ldc_I4_0));
        else if (act.StartsWith("str:")) il.Append(il.Create(OpCodes.Ldstr, act[4..]));
        else { Console.Error.WriteLine($"  x unknown action {act}"); failed++; continue; }
        il.Append(il.Create(OpCodes.Ret));
        Console.WriteLine($"  + {m.FullName} -> {act}");
    }
    dirty.Add(r[0]);
}

// ── P/Invoke entry points ──────────────────────────────────────────────────
foreach (var r in rules.Where(r => r[0] == "*" && r[1] == "pinvoke"))
{
    var mapFile = Path.IsPathRooted(r[3]) ? r[3] : Path.Combine(Path.GetDirectoryName(Path.GetFullPath(args[1]))!, r[3]);
    if (!File.Exists(mapFile)) { Console.Error.WriteLine($"  x pinvoke map {mapFile} not found"); failed++; continue; }
    var map = File.ReadAllLines(mapFile).Select(l => l.Split(' ')).Where(p => p.Length == 2).ToDictionary(p => p[0], p => p[1]);
    var asm = Load(r[2]);
    int renamed = 0, narrowed = 0, kept = 0;
    foreach (var t in asm.MainModule.GetTypes())
        foreach (var m in t.Methods.Where(m => m.HasPInvokeInfo))
        {
            var entry = string.IsNullOrEmpty(m.PInvokeInfo.EntryPoint) ? m.Name : m.PInvokeInfo.EntryPoint;
            if (!map.TryGetValue(entry, out var to) || to == "-") { kept++; continue; }
            if (to != entry) { m.PInvokeInfo.EntryPoint = to; renamed++; }
            foreach (var prm in m.Parameters)
                if (prm.MarshalInfo != null && prm.MarshalInfo.NativeType == NativeType.LPWStr)
                { prm.MarshalInfo = new MarshalInfo(NativeType.LPStr); narrowed++; }
        }
    if (renamed == 0) { Console.Error.WriteLine($"  x pinvoke {r[2]}: nothing renamed"); failed++; continue; }
    dirty.Add(r[2]);
    Console.WriteLine($"  + {r[2]}: {renamed} entry points renamed, {narrowed} wide-string parameters narrowed, {kept} left alone");
}

// ── redirects, across every assembly ───────────────────────────────────────
foreach (var r in rules.Where(r => r[0] == "*" && r[1] == "redirect"))
{
    var from = r[2]; // Type::method
    var target = Load(r[3]);
    var (tType, tMethod) = (r[4].Split("::")[0], r[4].Split("::")[1]);
    // Overloads: each call goes to the target overload with the same parameter types.
    var tos = target.MainModule.GetType(tType)?.Methods.Where(x => x.Name == tMethod).ToList();
    var to = tos?.FirstOrDefault();
    if (to == null) { Console.Error.WriteLine($"  x redirect target {r[4]} not found"); failed++; continue; }
    int hits = 0;
    foreach (var f in Directory.GetFiles(dir, "*.dll"))
    {
        var name = Path.GetFileName(f);
        if (name.Equals(r[3], StringComparison.OrdinalIgnoreCase)) continue;
        // engine modules keep their own calls; only game code is redirected
        if (name.StartsWith("UnityEngine.", StringComparison.OrdinalIgnoreCase)) continue;
        // cheap prefilter: the method name must appear in the file at all
        var bytes = File.ReadAllBytes(f);
        if (IndexOf(bytes, System.Text.Encoding.UTF8.GetBytes(from.Split("::")[1])) < 0) continue;
        AssemblyDefinition asm;
        try { asm = Load(name); } catch { continue; }
        int here = 0;
        foreach (var t in asm.MainModule.GetTypes())
            foreach (var m in t.Methods.Where(m => m.HasBody))
                foreach (var i in m.Body.Instructions)
                    if ((i.OpCode == OpCodes.Call || i.OpCode == OpCodes.Callvirt) && i.Operand is MethodReference mr
                        && $"{mr.DeclaringType.FullName}::{mr.Name}" == from)
                    {
                        var pick = to;
                        if (tos.Count > 1)
                        {
                            var sig = string.Join(",", mr.Parameters.Select(x => x.ParameterType.FullName));
                            pick = tos.FirstOrDefault(x => string.Join(",", x.Parameters.Select(y => y.ParameterType.FullName)) == sig);
                            if (pick == null) { Console.Error.WriteLine($"  x redirect {from}({sig}) in {name}: no such overload of {r[4]}"); failed++; continue; }
                        }
                        i.OpCode = OpCodes.Call;
                        i.Operand = asm.MainModule.ImportReference(pick);
                        here++;
                    }
        if (here > 0) { dirty.Add(name); hits += here; Console.WriteLine($"  + {name}: {here} call(s) {from} -> {r[4]}"); }
    }
    if (hits == 0) { Console.Error.WriteLine($"  x redirect {from}: no calls found"); failed++; }
}

// Written aside and swapped in afterwards: the resolver holds the files it read open.
foreach (var name in dirty) loaded[name].Write(Path.Combine(dir, name + ".patched"));
foreach (var a in loaded.Values) a.Dispose();
resolver.Dispose();
foreach (var name in dirty) File.Move(Path.Combine(dir, name + ".patched"), Path.Combine(dir, name), overwrite: true);
return failed == 0 ? 0 : 1;

static Instruction CloneInstruction(ILProcessor il, Instruction x) => x.Operand switch
{
    null => il.Create(x.OpCode),
    string s => il.Create(x.OpCode, s),
    MethodReference mr => il.Create(x.OpCode, mr),
    FieldReference fr => il.Create(x.OpCode, fr),
    TypeReference tr => il.Create(x.OpCode, tr),
    int n => il.Create(x.OpCode, n),
    sbyte n => il.Create(x.OpCode, n),
    VariableDefinition v => il.Create(x.OpCode, v),
    ParameterDefinition p => il.Create(x.OpCode, p),
    _ => throw new NotSupportedException($"cannot clone {x}"),
};

static int IndexOf(byte[] hay, byte[] needle)
{
    for (int i = 0; i + needle.Length <= hay.Length; i++)
    {
        int j = 0;
        while (j < needle.Length && hay[i + j] == needle[j]) j++;
        if (j == needle.Length) return i;
    }
    return -1;
}
