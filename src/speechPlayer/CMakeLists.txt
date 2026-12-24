add_library(speechPlayer STATIC
  src/speechPlayer.cpp
)
target_include_directories(speechPlayer PUBLIC include)
if(NOT MSVC)
  target_compile_options(speechPlayer PRIVATE "-fPIC")
endif()
