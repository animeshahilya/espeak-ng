list(APPEND _dict_compile_list
  ab af am an ar as az
  ba be bg bn bpy bs
  ca chr ckb cmn cop crh cs cv
  cy da de de_ch
  el en eo es et eu
  fa fi fo fr
  ga gd gn grc gu
  hak haw he hi hr ht hu hy
  ia id io is it
  ja jbo
  ka kaa kk kl kn kok ko ku ky
  la lb lfn lij lt lv
  mi mk ml mn mni mr ms mto mt my
  nci ne nl nog no
  om or
  pap pa piqd pl ps pt py
  qdb quc qu qya
  ro ru rup
  sc scn sd shn si sjn sk sl smj sq sr sv sw
  ta te tg ti th tk tn tr tt
  ug uk ur uz
  vi
  xex
  yue
)

set(DATA_DIST_ROOT ${CMAKE_CURRENT_BINARY_DIR})
set(DATA_DIST_DIR ${DATA_DIST_ROOT}/espeak-ng-data)
set(PHONEME_TMP_DIR ${DATA_DIST_ROOT}/phsource)
set(DICT_TMP_DIR ${DATA_DIST_ROOT}/dictsource)

set(DATA_SRC_DIR ${CMAKE_CURRENT_SOURCE_DIR}/espeak-ng-data)
set(PHONEME_SRC_DIR ${CMAKE_CURRENT_SOURCE_DIR}/phsource)
set(DICT_SRC_DIR ${CMAKE_CURRENT_SOURCE_DIR}/dictsource)

file(MAKE_DIRECTORY "${DATA_DIST_DIR}")
file(MAKE_DIRECTORY "${DICT_TMP_DIR}")
file(COPY "${DATA_SRC_DIR}/lang" DESTINATION "${DATA_DIST_DIR}")
file(COPY "${DATA_SRC_DIR}/voices/!v" DESTINATION "${DATA_DIST_DIR}/voices")
file(COPY "${PHONEME_SRC_DIR}" DESTINATION "${DATA_DIST_ROOT}")

set(ESPEAK_RUN_ENV ${CMAKE_COMMAND} -E env "ESPEAK_DATA_PATH=${DATA_DIST_ROOT}")
# if building with CMAKE_CROSSCOMPILING use the NativeBuild of espeak-ng
if(NATIVEBUILD)
  set(ESPEAK_RUN_CMD ${ESPEAK_RUN_ENV} $ENV{VALGRIND} "${NATIVEBUILD}")
  set(ESPEAK_BIN_DEP "")
else()
  set(ESPEAK_RUN_CMD ${ESPEAK_RUN_ENV} $ENV{VALGRIND} "$<TARGET_FILE:espeak-ng-bin>")
  set(ESPEAK_BIN_DEP "$<TARGET_FILE:espeak-ng-bin>")
endif()

add_custom_command(
  OUTPUT "${DATA_DIST_DIR}/intonations"
  COMMAND ${ESPEAK_RUN_CMD} --compile-intonations
  WORKING_DIRECTORY "${PHONEME_SRC_DIR}"
  COMMENT "Compile intonations"
  DEPENDS
    ${ESPEAK_BIN_DEP}
    "${PHONEME_SRC_DIR}/intonation"
)

set(_phon_deps "")

function(check_phon_deps _file)
  set(_file "${PHONEME_SRC_DIR}/${_file}")
  list(APPEND _phon_deps "${_file}")

  file(STRINGS "${_file}" _phon_incs REGEX "include .+")
  list(TRANSFORM _phon_incs REPLACE "^[ \t]*include[ \t]+" "")
  foreach(_inc ${_phon_incs})
    check_phon_deps(${_inc})
  endforeach(_inc)
  set(_phon_deps ${_phon_deps} PARENT_SCOPE)
endfunction(check_phon_deps)

check_phon_deps("phonemes")

add_custom_command(
  OUTPUT
    "${DATA_DIST_DIR}/phondata"
    "${DATA_DIST_DIR}/phondata-manifest"
    "${DATA_DIST_DIR}/phonindex"
    "${DATA_DIST_DIR}/phontab"
  COMMAND ${ESPEAK_RUN_CMD} --compile-phonemes
  WORKING_DIRECTORY "${PHONEME_SRC_DIR}"
  COMMENT "Compile phonemes"
  DEPENDS
    "${DATA_DIST_DIR}/intonations"
    ${ESPEAK_BIN_DEP}
    ${_phon_deps}
)

list(APPEND _dict_targets)

foreach(_dict_name ${_dict_compile_list})
  set(_dict_target "${DATA_DIST_DIR}/${_dict_name}_dict")
  set(_dict_deps "")
  list(APPEND _dict_targets ${_dict_target})
  list(APPEND _dict_deps
    "${DICT_SRC_DIR}/${_dict_name}_rules"
    "${DICT_SRC_DIR}/${_dict_name}_list"
  )

  if(EXISTS "${DICT_SRC_DIR}/extra/${_dict_name}_listx")
    option(EXTRA_${_dict_name} "Compile extra ${_dict_name} dictionary" ON)
    if(EXTRA_${_dict_name})
      list(APPEND _dict_deps "${DICT_SRC_DIR}/extra/${_dict_name}_listx")
    else()
      file(REMOVE "${DICT_TMP_DIR}/${_dict_name}_listx")
    endif()
  elseif(EXISTS "${DICT_SRC_DIR}/${_dict_name}_listx")
    list(APPEND _dict_deps "${DICT_SRC_DIR}/${_dict_name}_listx")
  endif()
  if(EXISTS "${DICT_SRC_DIR}/${_dict_name}_emoji")
    list(APPEND _dict_deps "${DICT_SRC_DIR}/${_dict_name}_emoji")
  endif()

  add_custom_command(
    OUTPUT "${_dict_target}"
    COMMAND ${CMAKE_COMMAND} -E copy ${_dict_deps} "${DICT_TMP_DIR}/"
    COMMAND ${ESPEAK_RUN_CMD} --compile=${_dict_name}
    WORKING_DIRECTORY "${DICT_TMP_DIR}"
    DEPENDS
      ${ESPEAK_BIN_DEP}
      "${DATA_DIST_DIR}/phondata"
      "${DATA_DIST_DIR}/intonations"
      ${_dict_deps}
  )
endforeach()

# Better pronunciation (fork, espeakOPTIONS bit 1): "<name>-better_dict" for
# each language in dictsource/better/ (written by
# android/tools/update_better_dicts.py), compiled from its better sources,
# with the usual file for any part it does not change.
file(GLOB _better_srcs RELATIVE "${DICT_SRC_DIR}/better" "${DICT_SRC_DIR}/better/*_*")
set(_better_names "")
foreach(_src ${_better_srcs})
  if(_src MATCHES "^([a-z_]+)_(rules|list|listx|emoji)$")
    list(APPEND _better_names ${CMAKE_MATCH_1})
  endif()
endforeach()
list(REMOVE_DUPLICATES _better_names)
set(_better_tmp "${DICT_TMP_DIR}/better")
file(MAKE_DIRECTORY "${_better_tmp}")
foreach(_dict_name ${_better_names})
  set(_dict_target "${DATA_DIST_DIR}/${_dict_name}-better_dict")
  list(APPEND _dict_targets ${_dict_target})
  set(_copy_cmds "")
  set(_dict_deps "")
  foreach(_kind rules list listx emoji)
    set(_src "")
    if(EXISTS "${DICT_SRC_DIR}/better/${_dict_name}_${_kind}")
      set(_src "${DICT_SRC_DIR}/better/${_dict_name}_${_kind}")
    elseif(EXISTS "${DICT_SRC_DIR}/extra/${_dict_name}_${_kind}" AND EXTRA_${_dict_name})
      set(_src "${DICT_SRC_DIR}/extra/${_dict_name}_${_kind}")
    elseif(EXISTS "${DICT_SRC_DIR}/${_dict_name}_${_kind}")
      set(_src "${DICT_SRC_DIR}/${_dict_name}_${_kind}")
    endif()
    if(_src)
      list(APPEND _dict_deps "${_src}")
      list(APPEND _copy_cmds COMMAND ${CMAKE_COMMAND} -E copy "${_src}" "${_better_tmp}/${_dict_name}-better_${_kind}")
    endif()
  endforeach()
  add_custom_command(
    OUTPUT "${_dict_target}"
    ${_copy_cmds}
    COMMAND ${ESPEAK_RUN_CMD} --better-pronunciation --compile=${_dict_name}
    WORKING_DIRECTORY "${_better_tmp}"
    DEPENDS
      ${ESPEAK_BIN_DEP}
      "${DATA_DIST_DIR}/phondata"
      "${DATA_DIST_DIR}/intonations"
      "${DATA_DIST_DIR}/${_dict_name}_dict"
      ${_dict_deps}
  )
endforeach()

# Russian words with ё, for Better pronunciation (android/tools/build_ru_yo.py)
add_custom_command(
  OUTPUT "${DATA_DIST_DIR}/ru-yo_dict"
  COMMAND ${CMAKE_COMMAND} -E copy "${DICT_SRC_DIR}/better/ru-yo.bin" "${DATA_DIST_DIR}/ru-yo_dict"
  DEPENDS "${DICT_SRC_DIR}/better/ru-yo.bin"
)
list(APPEND _dict_targets "${DATA_DIST_DIR}/ru-yo_dict")

add_custom_target(
  data ALL
  DEPENDS
    "${DATA_DIST_DIR}/intonations"
    "${DATA_DIST_DIR}/phondata"
    ${_dict_targets}
)
install(DIRECTORY ${DATA_DIST_DIR} DESTINATION share)
