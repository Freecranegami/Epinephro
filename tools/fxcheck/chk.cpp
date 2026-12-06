// Host-side check that an EpiShaders effect compiles (same compiler call as the app uses). Build and run:
//   g++ -std=c++17 -Iapp/src/main/cpp/epifx -Iapp/src/main/cpp/epifx/spirv tools/fxcheck/chk.cpp app/src/main/cpp/epifx/reshadefx/*.cpp -o chk
//   ./chk app/src/main/assets/epishaders EpiHDR.fx [bake]
#include <string>
#include <map>
#include <memory>
#include <cstdio>
#include <cstdint>
#include <vector>
#include "reshadefx/effect_parser.hpp"
#include "reshadefx/effect_preprocessor.hpp"
#include "reshadefx/effect_codegen.hpp"
struct Loaded {
    std::string file;
    reshadefx::effect_module mod;
    std::map<std::string, std::string> spv;   // entry point -> SPIR-V binary
    std::string log;
};

bool compileEffect(const std::string &root, const std::string &file, uint32_t w, uint32_t h, bool wantCode, Loaded &out, bool bake = false) {
    out.file = file;
    reshadefx::preprocessor pp;
    pp.add_macro_definition("__RESHADE__", "60000");
    pp.add_macro_definition("__RESHADE_PERMUTATION__", "0");
    pp.add_macro_definition("__RESHADE_PERFORMANCE_MODE__", bake ? "1" : "0");
    pp.add_macro_definition("__VENDOR__", "20803");
    pp.add_macro_definition("__DEVICE__", "0");
    pp.add_macro_definition("__RENDERER__", "0x20000");
    pp.add_macro_definition("__APPLICATION__", "0");
    pp.add_macro_definition("BUFFER_WIDTH", std::to_string(w));
    pp.add_macro_definition("BUFFER_HEIGHT", std::to_string(h));
    pp.add_macro_definition("BUFFER_RCP_WIDTH", "(1.0 / BUFFER_WIDTH)");
    pp.add_macro_definition("BUFFER_RCP_HEIGHT", "(1.0 / BUFFER_HEIGHT)");
    pp.add_macro_definition("BUFFER_COLOR_SPACE", "1");
    pp.add_macro_definition("BUFFER_COLOR_FORMAT", "0");
    pp.add_macro_definition("BUFFER_COLOR_BIT_DEPTH", "8");
    pp.add_include_path(root + "/Shaders");
    pp.add_include_path(root + "/Textures");
    pp.append_string(
        "#define tex2Doffset(s, coords, offset) tex2D(s, coords, offset)\n"
        "#define tex2Dlodoffset(s, coords, offset) tex2Dlod(s, coords, offset)\n"
        "#define tex2Dgather(s, t, c) tex2Dgather##c(s, t)\n"
        "#define tex2Dgatheroffset(s, t, o, c) tex2Dgather##c(s, t, o)\n"
        "#define tex2Dgather0 tex2DgatherR\n#define tex2Dgather1 tex2DgatherG\n#define tex2Dgather2 tex2DgatherB\n#define tex2Dgather3 tex2DgatherA\n");
    bool ok = pp.append_file(root + "/Shaders/" + file);
    out.log += pp.errors();
    if (!ok) return false;
    std::unique_ptr<reshadefx::codegen> cg(reshadefx::create_codegen_spirv(true, false, bake /* settings become constants the GPU compiler can fold */, false, true /* flip y: D3D style texcoords */));
    reshadefx::parser ps;
    ok = ps.parse(pp.output(), cg.get());
    out.log += ps.errors();
    if (!ok) return false;
    out.mod = cg->module();
    if (wantCode) {
        for (auto &e : out.mod.entry_points) {
            std::string bin, asmb, err;
            if (!cg->assemble_code_for_entry_point(e.first, bin, asmb, err)) { out.log += "assemble " + e.first + ": " + err + "\n"; return false; }
            out.spv[e.first] = std::move(bin);
        }
    }
    return true;
}


int main(int argc,char**argv){ Loaded L; bool ok=compileEffect(argv[1],argv[2],1080,2400,true,L,argc>3);
 printf("%s: %s\n%s\n",argv[2],ok?"OK":"FAILED",L.log.c_str()); if(ok){ printf("entry points %zu, textures %zu, techniques %zu\n",L.mod.entry_points.size(),L.mod.textures.size(),L.mod.techniques.size()); for(auto&t:L.mod.techniques) printf(" technique %s: %zu passes\n",t.name.c_str(),t.passes.size()); } return ok?0:1; }
