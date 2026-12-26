include(FetchContent)
set(CMAKE_POLICY_DEFAULT_CMP0077 NEW)
set(BUILD_SHARED_LIBS OFF)
set(ENABLE_LIBKRB5 OFF)
set(ENABLE_GSSAPI OFF)
set(ENABLE_UTILS OFF)
set(ENABLE_LIBDCERPC OFF)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
FetchContent_Declare(libsmb2
    URL https://codeload.github.com/sahlberg/libsmb2/tar.gz/994bc153788935882a3079ca2dfc355312d37aba
    URL_HASH SHA256=c1d1c363eb3e06fde559088afcc56a8bd59e21f968d4e2781b67f6e8b06e7df4
)
FetchContent_MakeAvailable(libsmb2)
add_library(ddsmb SHARED smb.cpp)
target_compile_features(ddsmb PRIVATE cxx_std_17)
target_link_libraries(ddsmb PRIVATE smb2)
