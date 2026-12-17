#!/usr/bin/env node
// G4: static wiring check for the Scruple default wallet + Scruple Tips feature.
// Greps the source tree for the load-bearing connections so a refactor that drops
// one of them fails the gate. Each check is (label, file, pattern).
import { readFileSync } from "node:fs";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const root = resolve(dirname(fileURLToPath(import.meta.url)), "..");
const src = (p) => join(root, "app/src/main/kotlin/com/scroop/app", p);

const checks = [
  // Wallet mode + repository
  ["SCRUPLE wallet mode exists", src("repo/WalletModeRepository.kt"), /SCRUPLE/],
  ["ScrupleRepository wraps the SDK", src("repo/scruple/ScrupleRepository.kt"), /class ScrupleRepository/],
  ["default mainnet federation shipped", src("repo/scruple/ScrupleRepository.kt"), /scruple\.grownostr\.org/],
  ["mainnet network configured", src("repo/scruple/ScrupleRepository.kt"), /ScrupleNetwork\.MAINNET/],

  // Kind:10022 tip configuration discovery
  ["kind:10022 config codec", src("nostr/NipScrupleTips.kt"), /const val KIND_CONFIG = 10022/],
  ["ProfileRepository stores kind:10022 config", src("repo/ProfileRepository.kt"), /updateScrupleConfigFromEvent/],
  ["onboarding publishes kind:10022 config", src("viewmodel/OnboardingViewModel.kt"), /NipScrupleTips\.KIND_CONFIG/],
  ["wallet publishes kind:10022 config", src("viewmodel/WalletViewModel.kt"), /NipScrupleTips\.KIND_CONFIG/],
  ["onboarding defaults wallet mode to SCRUPLE", src("viewmodel/OnboardingViewModel.kt"), /setMode\(WalletMode\.SCRUPLE\)/],

  // Tips codec + send + receive
  ["kind:9322 codec", src("nostr/NipScrupleTips.kt"), /const val KIND = 9322/],
  ["tip manager sends context-bound P2PK + publishes", src("viewmodel/ScrupleTipManager.kt"), /sendP2pkWithContext/],
  ["tip receiver auto-claims", src("viewmodel/ScrupleTipReceiver.kt"), /handleTipEvent/],

  // Subscription + routing
  ["tips REQ at startup", src("viewmodel/StartupCoordinator.kt"), /ClientMessage\.req\("tips"/],
  ["EventRouter routes tips subscription", src("viewmodel/EventRouter.kt"), /subscriptionId == "tips"/],
  ["tips kept across reconnects", src("relay/RelayPool.kt"), /"tips"/],
  ["tips tracked in SubscriptionTracker", src("relay/SubscriptionTracker.kt"), /"tips"/],

  // ViewModel + UI wiring
  ["FeedViewModel constructs scruple deps", src("viewmodel/FeedViewModel.kt"), /ScrupleTipReceiver\(/],
  ["FeedViewModel exposes ScrupleTipManager", src("viewmodel/FeedViewModel.kt"), /ScrupleTipManager\(/],
  ["WalletViewModel supports SCRUPLE wallet tab", src("viewmodel/WalletViewModel.kt"), /WalletTab\.SCRUPLE/],
  ["WalletScreen branches to Scruple screen", src("ui/screen/WalletScreen.kt"), /ScrupleWalletScreen\(/],
  ["WalletScreen switcher offers Scruple tab", src("ui/screen/WalletScreen.kt"), /onSelectTab\(WalletTab\.SCRUPLE\)/],
  ["Scruple wallet screen exists", src("ui/screen/ScrupleWalletScreen.kt"), /fun ScrupleWalletScreen/],
  ["ZapDialog swaps to tip mode on Scruple tip config", src("ui/component/ZapDialog.kt"), /supportsScrupleTips == true/],
  ["tip sheet composer exists", src("ui/component/ScrupleTipSheet.kt"), /fun ScrupleTipSheet/],
  ["Scruple burst animation component", src("ui/component/ScrupleTipAnimation.kt"), /fun ScrupleBurstEffect/],
  ["Navigation provides tip UI handle", src("Navigation.kt"), /LocalScrupleTipUi provides/],
  ["Navigation reacts to claimed tips", src("Navigation.kt"), /scrupleTipReceiver\.claimed/],
];

const failed = [];
for (const [label, file, pattern] of checks) {
  let text;
  try {
    text = readFileSync(file, "utf8");
  } catch {
    failed.push(`${label}: cannot read ${file}`);
    continue;
  }
  if (!pattern.test(text)) failed.push(`${label}: ${pattern} not found in ${file}`);
}

if (failed.length > 0) {
  console.error(`wiring FAIL (${failed.length}/${checks.length}):`);
  for (const f of failed) console.error("  " + f);
  process.exit(1);
}
console.log(`wiring ok (${checks.length} checks)`);
