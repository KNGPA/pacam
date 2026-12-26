; Installateur Windows du plugin PACAM (NSIS)
Unicode true
!include "MUI2.nsh"
!include "x64.nsh"
!include "LogicLib.nsh"
!define CLE "Software\Microsoft\Windows\CurrentVersion\Uninstall\PACAM-OBS"
Name "PACAM pour OBS"
OutFile "${SORTIE}"
RequestExecutionLevel admin
SetCompressor /SOLID lzma
ShowInstDetails nevershow
BrandingText "PACAM ${VERSION}"
VIProductVersion "${VERSION}.0"
VIAddVersionKey /LANG=1036 "ProductName" "PACAM pour OBS"
VIAddVersionKey /LANG=1036 "FileDescription" "Installateur du plugin PACAM pour OBS"
VIAddVersionKey /LANG=1036 "FileVersion" "${VERSION}"
VIAddVersionKey /LANG=1036 "LegalCopyright" "PACAM"

!define MUI_WELCOMEPAGE_TITLE "Installer PACAM pour OBS"
!define MUI_WELCOMEPAGE_TEXT "PACAM ajoute à OBS une source qui utilise ton téléphone comme caméra.$\r$\n$\r$\nFerme OBS avant de continuer. Il faut OBS 30 ou plus récent."
!define MUI_FINISHPAGE_TITLE "PACAM est installé"
!define MUI_FINISHPAGE_TEXT "Ouvre OBS. Dans « Sources », clique sur + et choisis « PACAM (caméra du téléphone) »."
!insertmacro MUI_PAGE_WELCOME
!insertmacro MUI_PAGE_INSTFILES
!insertmacro MUI_PAGE_FINISH
!insertmacro MUI_UNPAGE_CONFIRM
!insertmacro MUI_UNPAGE_INSTFILES
!insertmacro MUI_LANGUAGE "French"

!macro PREPARER
  SetShellVarContext all
  ${If} ${RunningX64}
    SetRegView 64
  ${EndIf}
  StrCpy $INSTDIR "$APPDATA\obs-studio\plugins\pacam"
!macroend

Function .onInit
  !insertmacro PREPARER
  ${IfNot} ${RunningX64}
    MessageBox MB_ICONSTOP "PACAM demande Windows 64 bits." /SD IDOK
    Abort
  ${EndIf}
FunctionEnd

Function un.onInit
  !insertmacro PREPARER
FunctionEnd

; Arrête notre adb et vérifie qu'OBS ne tient plus la DLL.
!macro LIBERER
  ${If} ${FileExists} "$INSTDIR\data\adb\adb.exe"
    nsExec::Exec '"$INSTDIR\data\adb\adb.exe" kill-server'
    Pop $0
  ${EndIf}
  reessayer:
  IfFileExists "$INSTDIR\bin\64bit\pacam.dll" 0 libre
  ClearErrors
  Delete "$INSTDIR\bin\64bit\pacam.dll"
  IfErrors 0 libre
    MessageBox MB_RETRYCANCEL|MB_ICONEXCLAMATION "OBS est encore ouvert. Ferme-le, puis clique sur Réessayer." /SD IDCANCEL IDRETRY reessayer
    Abort
  libre:
!macroend

Section
  !insertmacro LIBERER
  SetOutPath "$INSTDIR\bin\64bit"
  File "${STAGE}/bin/64bit/pacam.dll"
  SetOutPath "$INSTDIR\data"
  File /r "${STAGE}/data/*"
  WriteUninstaller "$INSTDIR\desinstaller.exe"
  WriteRegStr HKLM "${CLE}" "DisplayName" "PACAM pour OBS"
  WriteRegStr HKLM "${CLE}" "DisplayVersion" "${VERSION}"
  WriteRegStr HKLM "${CLE}" "Publisher" "PACAM"
  WriteRegStr HKLM "${CLE}" "UninstallString" '"$INSTDIR\desinstaller.exe"'
  WriteRegDWORD HKLM "${CLE}" "NoModify" 1
  WriteRegDWORD HKLM "${CLE}" "NoRepair" 1
SectionEnd

Section Uninstall
  !insertmacro LIBERER
  RMDir /r "$INSTDIR\bin"
  RMDir /r "$INSTDIR\data"
  Delete "$INSTDIR\desinstaller.exe"
  RMDir "$INSTDIR"
  DeleteRegKey HKLM "${CLE}"
SectionEnd
