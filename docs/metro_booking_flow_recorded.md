# Mumbai Metro Line 1 — WhatsApp booking flow (recorded live 17 Oct 2026, 23:38–23:45)

Bot: WhatsApp chat with **Mumbai Metro Line 1 Ticketing** (+919670008889), verified "Mumbai Metro One" business account.
Platform: Billeasy — `mumbaimetroone-alpha.billeasy.in` (opens in WhatsApp in-app browser, `com.whatsapp.iab.IABWebCoreActivity`).

## Steps (exact UI text recorded)

1. Send any greeting ("Hi") to the bot.
   → Bot replies: "Welcome to Mumbai Metro One / Hi <name>, share eTicket Code - NNNN to purchase your metro eTicket from the ticketing counter (valid for 5 min) OR Book your eTicket now & skip the queue!"
   Buttons: **Book Now** (link-style, box-arrow icon) and **Retrieve Ticket/Pass**.
   Note: a quick-reply styled "Book Now" sends a quoted message; the bot then resends the menu with the link-style button. Keep tapping the link-style one until the browser opens.

2. Tap **Book Now** → WhatsApp in-app browser opens `mumbaimetroone-alpha.billeasy.in`.
   - Tabs: **e-Ticket** (default) / e-Pass
   - **Fast booking** chips: "Andheri → Azad Nagar" (pre-checked), "Ghatkopar → Azad Nagar", ...
   - Dropdowns: "Choose Your Source Station" / "Choose Your Destination Station" + swap button.
   - Tapping the fast-booking chip fills both dropdowns (Andheri → Azad Nagar).

3. Journey options revealed after stations chosen:
   - **Single** (₹10) / **Return** (₹20) toggle. Price line: "₹10 per passenger for Single journey ticket".
   - Quantity stepper (default 1).
   - Primary button: **Proceed ₹10** (amount varies).

4. Tap **Proceed** → page "**Ticket Summary**": From/To, Journey Type, Amount; note "After successful payment, you will receive your ticket(s) on your WhatsApp number."

5. Tap **Pay Online** (globe icon) → bottom sheet "**Select Your Online Options**":
   - "Other Methods" (cards)
   - "**UPI Payment**" — "Pay with your preferred installed apps"

6. Tap **UPI Payment** → dialog: "A UPI payment option for your eTicket(s) will be sent to your WhatsApp shortly. Please click 'Continue' to proceed." → **Continue**.

7. App returns to the chat → native **ORDER card** message:
   - "ORDER #OM<yyyyMMddHHmmss>…" / "Ticket" / "Quantity 1" / "Total ₹10.00" / "From Andheri to Azad Nagar for single" / "please pay within 5 minutes."
   - Buttons: **View order** + **Pay now** (greyed once paid).

8. Tap **Pay now** → `com.whatsapp.payments.indiaupi.ui.IndiaUpiQuickBuyActivity` — WhatsApp "**Confirm payment**" sheet:
   - "Send to: Mumbai Metro Line 1 Ticketing — UPI ID: mumbaimetropg@axl"
   - "Using **GooglePay**" + **Change** (switch to WhatsApp's own UPI / other apps)
   - "Total ₹10.00"
   - Button: "**PAY WITH GOOGLEPAY**" (label follows selected app; UPI Lite is PIN-less under ₹200)

9. After payment → chat shows "Status: Order complete / Your ticket request has been processed. You'll get your ticket on your number." → bot sends "Your eTicket from X to Y for a <single/return> journey." + **View eTicket**.

10. Tap **View eTicket** → in-app browser eTicket page:
    - Header: "Mumbai Metro One | <date>, <time>"
    - Large **QR code** (left)
    - Tabs: "**Outward**" / "**Return**" (return tickets have two QRs; outward shown first)
    - From/To, Platform No., Price
    - "Book Again", "Need help to exit?" widgets.

## Hard constraints learned

- The chat buttons and the payment sheet are **native WhatsApp app UI** — no browser (Camoufox, GeckoView, WhatsApp Web) can drive them. WhatsApp Web does **not** support India UPI payments (mobile app only).
  → automation must drive the WhatsApp **app** (accessibility service), same pattern as the Beehive flow.
- Order is tied to the user's WhatsApp number automatically; must book from within the chat (not a plain browser).
- Order expires unpaid in 5 minutes (my ₹10 test order created at 11:42 pm expired, nothing charged).
- Web form inside IAB: NOT visible in plain `uiautomator` dumps; needs AutoMate's AccessibilityService with enhanced web accessibility to read nodes (test pending).
- QR capture plan: after "View eTicket", `AccessibilityService.takeScreenshot()` (Android 13 ✓), crop QR area, save to app files; pop full-screen near boarding station (station point on map + 1 h rule).
