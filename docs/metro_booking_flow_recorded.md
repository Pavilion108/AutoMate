# Mumbai Metro Line 1 — Automated Headless Cloud Booking Architecture
*Updated November 2026*

## Breakthrough Architecture: Headless Cloud Browser + Mobile Native UPI

Previously, attempting this on-device required invasive Android Accessibility UI tapping to open WhatsApp and navigate in-app webviews. 
With our Headless Cloud Browser architecture using Playwright with a persistent authenticated WhatsApp Web profile (`~/.config/automate/whatsapp-profile`), **100% of the booking interaction runs headlessly in the cloud**:

```
[AutoMate App / Trigger]
          │
          ▼
[Cloud Engine (Playwright Headless)]
  1. Opens WhatsApp Web (chat: +919670008889)
  2. Sends "Hi"
  3. Clicks "[Book Now]"
  4. Extracts Billeasy dynamic session URL
  5. Navigates Billeasy portal headlessly
  6. Selects Fast Booking chip (Andheri -> Azad Nagar)
  7. Confirms Journey (Single / Return) -> "Proceed ₹10"
  8. Clicks "Pay Online" -> selects "UPI Payment"
  9. Clicks "Continue"
          │
          ▼
[Mumbai Metro One / Billeasy]
  Dispatches official native WhatsApp Payment Order
  (ORDER #OM... with interactive "[Review and pay]" button)
          │
          ▼
[User Phone / WhatsApp Chat]
  User simply taps "[Review and pay]" to approve ₹10 UPI PIN
          │
          ▼
[Metro Bot generates eTicket QR Code]
          │
          ▼
[Cloud Engine fetches ticket QR -> AutoMate displays full-screen]
```

## Step-by-Step Flow & Verification Points

1. **Bot Greeting & Initiation**:
   - Cloud engine loads `https://web.whatsapp.com/send?phone=919670008889&text=Hi`.
   - Metro bot responds with greeting and interactive `[Book Now]` button.
   
2. **Dynamic Billeasy Portal**:
   - Headless engine clicks `[Book Now]` and captures the external token link dialog.
   - Billeasy session opens headlessly in background context.

3. **Journey Selection**:
   - Fast booking chip `Andheri -> Azad Nagar` is clicked.
   - Price evaluated (₹10 Single / ₹20 Return).
   - "Proceed ₹10" clicked.

4. **Payment Gateway Dispatch**:
   - "Pay Online" selected.
   - Gateway choice: "UPI Payment" selected.
   - Modal prompt: "A UPI payment option for your eTicket(s) will be sent to your WhatsApp shortly. Please click 'Continue' to proceed."
   - Click "Continue".

5. **Human Action Required**:
   - Billeasy triggers WhatsApp native order delivery directly to the chat:
     `ORDER #OM... Ticket Quantity 1 Total ₹10.00 From Andheri to Azad Nagar for single please pay within 5 minutes.`
   - User receives interactive button: `[Review and pay]`.
   - **Only human step**: User taps `[Review and pay]` on phone and authorizes via UPI app/UPI PIN (required by RBI security).

6. **Ticket Retrieval**:
   - Once paid, bot sends "Your eTicket from Andheri to Azad Nagar... [View eTicket]".
   - Headless cloud engine intercepts the ticket, retrieves the QR image, and uploads to AutoMate.
