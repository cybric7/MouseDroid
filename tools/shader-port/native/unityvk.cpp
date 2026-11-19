// unityvk -- batch DXBC -> Vulkan GLSL -> SPIR-V, the way Unity's own Vulkan
// pipeline does it (HLSLcc, then glslang).
//
// Usage: unityvk <jobfile>
//
// One job per line, tab separated:
//   <outprefix> \t <hlslcc flags, hex> \t <stage.dxbc>[|<stage.dxbc>...]
//
// Stages of one program are translated in pipeline order with ONE shared
// GLSLCrossDependencyData, so varying locations and resource bindings agree
// between them. For each stage n it writes <outprefix>.<n>.glsl and
// <outprefix>.<n>.spv; failures go to <outprefix>.err. One process handles
// the whole batch: tens of thousands of programs at two process launches
// apiece would spend more time starting than converting.

#include <cstdio>
#include <cstdint>
#include <fstream>
#include <sstream>
#include <string>
#include <vector>

#include "hlslcc.h"
#include <glslang/Public/ShaderLang.h>
#include <glslang/Public/ResourceLimits.h>
#include <glslang/SPIRV/GlslangToSpv.h>

namespace {

struct Diag : HLSLccReflection {
    std::string log;
    void OnDiagnostics(const std::string& e, int line, bool isError) override {
        log += (isError ? "error: " : "warning: ") + e + " (line " + std::to_string(line) + ")\n";
    }
};

bool readFile(const std::string& p, std::string& out) {
    std::ifstream f(p, std::ios::binary);
    if (!f) return false;
    std::ostringstream ss; ss << f.rdbuf(); out = ss.str();
    return true;
}

void writeFile(const std::string& p, const void* d, size_t n) {
    std::ofstream f(p, std::ios::binary);
    f.write((const char*)d, (std::streamsize)n);
}

EShLanguage stageOf(int glType) {
    switch (glType) {
        case 0x8B31: return EShLangVertex;
        case 0x8B30: return EShLangFragment;
        case 0x8DD9: return EShLangGeometry;
        case 0x8E88: return EShLangTessControl;
        case 0x8E87: return EShLangTessEvaluation;
        case 0x91B9: return EShLangCompute;
    }
    return EShLangCount;
}

// Program-stage flag for a DXBC program-type token (high 16 bits of the
// version token: 0 pixel, 1 vertex, 2 geometry, 3 hull, 4 domain, 5 compute).
uint32_t psFlagOf(const std::string& dxbc) {
    // SHDR/SHEX chunk: version token is its first dword.
    if (dxbc.size() < 32 || dxbc.compare(0, 4, "DXBC") != 0) return 0;
    uint32_t n = *(const uint32_t*)(dxbc.data() + 28);
    for (uint32_t i = 0; i < n; i++) {
        uint32_t off = *(const uint32_t*)(dxbc.data() + 32 + 4 * i);
        if (dxbc.compare(off, 4, "SHDR") == 0 || dxbc.compare(off, 4, "SHEX") == 0) {
            uint32_t ver = *(const uint32_t*)(dxbc.data() + off + 8);
            switch (ver >> 16) {
                case 0: return PS_FLAG_PIXEL_SHADER;
                case 1: return PS_FLAG_VERTEX_SHADER;
                case 2: return PS_FLAG_GEOMETRY_SHADER;
                case 3: return PS_FLAG_HULL_SHADER;
                case 4: return PS_FLAG_DOMAIN_SHADER;
            }
        }
    }
    return 0;
}

bool toSpirv(EShLanguage stage, const std::string& glsl, std::vector<unsigned>& spv, std::string& log) {
    glslang::TShader sh(stage);
    const char* src = glsl.c_str();
    sh.setStrings(&src, 1);
    sh.setEnvInput(glslang::EShSourceGlsl, stage, glslang::EShClientVulkan, 100);
    sh.setEnvClient(glslang::EShClientVulkan, glslang::EShTargetVulkan_1_0);
    sh.setEnvTarget(glslang::EShTargetSpv, glslang::EShTargetSpv_1_0);
    EShMessages msg = (EShMessages)(EShMsgSpvRules | EShMsgVulkanRules);
    if (!sh.parse(GetDefaultResources(), 100, false, msg)) {
        log += "glslang parse: "; log += sh.getInfoLog(); log += "\n";
        return false;
    }
    glslang::TProgram prog;
    prog.addShader(&sh);
    if (!prog.link(msg)) {
        log += "glslang link: "; log += prog.getInfoLog(); log += "\n";
        return false;
    }
    glslang::SpvOptions opt;
    opt.disableOptimizer = true;
    opt.generateDebugInfo = false;
    glslang::GlslangToSpv(*prog.getIntermediate(stage), spv, &opt);
    return true;
}

std::vector<std::string> split(const std::string& s, char c) {
    std::vector<std::string> v; std::string cur;
    for (char ch : s) { if (ch == c) { v.push_back(cur); cur.clear(); } else cur += ch; }
    v.push_back(cur);
    return v;
}

} // namespace

// Mode "spv": one job per line, tab separated: <in.glsl> \t <stage> \t <out.spv>
// stage is vert/frag/geom/tesc/tese/comp. Errors go to <out.spv>.err.
static int runSpv(std::ifstream& jobs) {
    std::string line;
    int ok = 0, failed = 0;
    while (std::getline(jobs, line)) {
        if (!line.empty() && line.back() == '\r') line.pop_back();
        if (line.empty() || line[0] == '#') continue;
        auto f = split(line, '\t');
        if (f.size() < 3) continue;
        static const std::pair<const char*, EShLanguage> kStages[] = {
            {"vert", EShLangVertex}, {"frag", EShLangFragment}, {"geom", EShLangGeometry},
            {"tesc", EShLangTessControl}, {"tese", EShLangTessEvaluation}, {"comp", EShLangCompute}};
        EShLanguage st = EShLangCount;
        for (auto& s : kStages) if (f[1] == s.first) st = s.second;
        std::string glsl, log;
        std::vector<unsigned> spv;
        bool good = st != EShLangCount && readFile(f[0], glsl) && toSpirv(st, glsl, spv, log);
        if (good) { writeFile(f[2], spv.data(), spv.size() * 4); std::remove((f[2] + ".err").c_str()); ok++; }
        else { if (log.empty()) log = "bad job: " + line + "\n"; writeFile(f[2] + ".err", log.data(), log.size()); failed++; }
    }
    printf("unityvk spv: %d ok, %d failed\n", ok, failed);
    return failed ? 1 : 0;
}

int main(int argc, char** argv) {
    // unityvk <jobfile>          HLSLcc + glslang in one go (outputs .glsl and .spv)
    // unityvk hlsl <jobfile>     HLSLcc only (outputs .glsl)
    // unityvk spv <jobfile>      glslang only
    if (argc < 2) { fprintf(stderr, "usage: unityvk [hlsl|spv] <jobfile>\n"); return 2; }
    std::string mode = argc >= 3 ? argv[1] : "both";
    std::ifstream jobs(argc >= 3 ? argv[2] : argv[1]);
    if (!jobs) { fprintf(stderr, "cannot open job file\n"); return 2; }
    glslang::InitializeProcess();
    if (mode == "spv") { int r = runSpv(jobs); glslang::FinalizeProcess(); return r; }
    const bool compile = mode != "hlsl";

    std::string line;
    int ok = 0, failed = 0;
    while (std::getline(jobs, line)) {
        if (!line.empty() && line.back() == '\r') line.pop_back();
        if (line.empty() || line[0] == '#') continue;
        auto f = split(line, '\t');
        if (f.size() < 3) continue;
        const std::string& out = f[0];
        unsigned flags = (unsigned)std::stoul(f[1], nullptr, 16);
        auto stages = split(f[2], '|');

        std::vector<std::string> dxbc(stages.size());
        GLSLCrossDependencyData deps;
        std::string log;
        bool good = true;
        for (size_t i = 0; i < stages.size() && good; i++) {
            if (!readFile(stages[i], dxbc[i])) { log += "cannot read " + stages[i] + "\n"; good = false; break; }
            deps.ui32ProgramStages |= psFlagOf(dxbc[i]);
        }
        // HLSLcc resets the shared varying table when it starts a pixel shader: it expects the
        // pixel stage first, so its inputs fix the locations (and interpolation modes) and the
        // earlier stages' outputs follow them. Any other order leaves the stages disagreeing
        // whenever the pixel shader reads only some of the varyings.
        std::vector<size_t> order;
        for (size_t i = 0; i < stages.size() && good; i++) if (psFlagOf(dxbc[i]) == PS_FLAG_PIXEL_SHADER) order.push_back(i);
        for (size_t i = 0; i < stages.size() && good; i++) if (psFlagOf(dxbc[i]) != PS_FLAG_PIXEL_SHADER) order.push_back(i);
        for (size_t oi = 0; oi < order.size() && good; oi++) {
            size_t i = order[oi];
            Diag diag;
            HLSLccSamplerPrecisionInfo prec;
            GlExtensions ext = {};
            GLSLShader res;
            int r = TranslateHLSLFromMem(dxbc[i].data(), flags, LANG_440, &ext, &deps, prec, diag, &res);
            log += diag.log;
            if (!r) { log += "hlslcc failed on stage " + std::to_string(i) + "\n"; good = false; break; }
            std::string base = out + "." + std::to_string(i);
            writeFile(base + ".glsl", res.sourceCode.data(), res.sourceCode.size());
            if (!compile) continue;
            std::vector<unsigned> spv;
            if (!toSpirv(stageOf(res.shaderType), res.sourceCode, spv, log)) { good = false; break; }
            writeFile(base + ".spv", spv.data(), spv.size() * 4);
        }
        if (good) { ok++; std::remove((out + ".err").c_str()); }
        else { failed++; writeFile(out + ".err", log.data(), log.size()); }
    }
    glslang::FinalizeProcess();
    printf("unityvk: %d ok, %d failed\n", ok, failed);
    return failed ? 1 : 0;
}
