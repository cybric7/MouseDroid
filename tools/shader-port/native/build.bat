@echo off
rem Builds unityvk.exe against the toolchain under _ref\native\out (see _ref\native\build.bat).
call "C:\Program Files (x86)\Microsoft Visual Studio\2022\BuildTools\VC\Auxiliary\Build\vcvars64.bat" >nul || exit /b 1
set H=%~dp0
set T=%~dp0..\..\..\_ref\native\out
cl /nologo /O2 /EHsc /std:c++17 /MD /DNDEBUG "%H%unityvk.cpp" /I"%T%\include" /I"%T%\include\hlslcc" /I"%~dp0..\..\..\_ref\native\HLSLcc\include" /Fo"%H%unityvk.obj" /Fe"%H%unityvk.exe" /link /LIBPATH:"%T%\lib" hlslcc.lib glslang.lib SPIRV.lib MachineIndependent.lib GenericCodeGen.lib OSDependent.lib glslang-default-resource-limits.lib || exit /b 2
echo BUILD OK
