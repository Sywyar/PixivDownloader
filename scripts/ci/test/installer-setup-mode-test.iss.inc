function ModeActivePopup(Window: Longword): Longword;
external 'GetLastActivePopup@user32.dll stdcall';
function ModeButton(Window: Longword; Id: Integer): Longword;
external 'GetDlgItem@user32.dll stdcall';
function ModeWindowText(Window: Longword; Buffer: String; Size: Integer): Integer;
external 'GetWindowTextW@user32.dll stdcall';
function ModeNextWindow(Window: Longword; Command: Integer): Longword;
external 'GetWindow@user32.dll stdcall';
function ModeMessage(Window, Msg, WParam, LParam: Longword): Longint;
external 'SendMessageW@user32.dll stdcall';

var ModeReady, ModePreparing: Boolean;

procedure InspectModeDialog;
var Popup, Child, Button: Longword; Prompt, Text: String; Size: Integer;
begin
  if not ModePreparing then exit;
  Popup := ModeActivePopup(WizardForm.Handle);
  if (Popup = 0) or (Popup = WizardForm.Handle) or (ModeButton(Popup, IDYES) = 0) or
     (ModeButton(Popup, IDNO) = 0) then exit;
  PreviewKillTimer(PreviewTableHost.Handle, 2);
  { DM_GETDEFID returns the default control ID in the low word. }
  Log('MODE_DEFAULT:' + IntToStr(ModeMessage(Popup, $0400, 0, 0) and $FFFF));
  Prompt := '';
  Child := ModeNextWindow(Popup, 5);
  while Child <> 0 do begin
    Text := StringOfChar(#0, 4096);
    Size := ModeWindowText(Child, Text, Length(Text));
    if Size > Length(Prompt) then Prompt := Copy(Text, 1, Size);
    Child := ModeNextWindow(Child, 2);
  end;
  Log('MODE_PROMPT:' + Prompt);
  if ExpandConstant('{param:ACTION|no}') = 'yes' then Button := ModeButton(Popup, IDYES)
    else Button := ModeButton(Popup, IDNO);
  PostMessage(Button, $00F5, 0, 0);
end;

<event('ShouldSkipPage')>
function SkipModeTestPreview(PageID: Integer): Boolean;
begin Result := PageID = PluginPreviewPage.ID; end;

<event('CurPageChanged')>
procedure AdvanceModeWizard(PageID: Integer);
begin
  if WizardSilent or ModeReady or (PageID = wpPreparing) or (PageID = wpInstalling) then exit;
  if PageID = wpReady then begin
    ModeReady := True;
    Log('MODE_CLICK_INSTALL');
  end;
  PostMessage(WizardForm.NextButton.Handle, $00F5, 0, 0);
end;

function PrepareToInstall(var NeedsRestart: Boolean): String;
begin
  ModePreparing := True;
  Log('MODE_PREPARE:' + WizardDirValue);
  Log('MODE_LANGUAGE:' + ActiveLanguage);
  if not WizardSilent then PreviewSetTimer(PreviewTableHost.Handle, 2, 25, 0);
  Result := PrepareModeTestProduction(NeedsRestart);
  if not WizardSilent then PreviewKillTimer(PreviewTableHost.Handle, 2);
  ModePreparing := False;
  Log('MODE_RESULT:' + Result);
  { Always stop this fixture before installation, even if the production hook moves. }
  if Result = '' then Result := 'unexpected empty preinstallation result';
  if not WizardSilent then PostMessage(WizardForm.CancelButton.Handle, $00F5, 0, 0);
end;
