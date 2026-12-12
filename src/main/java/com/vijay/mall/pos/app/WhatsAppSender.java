package com.vijay.mall.pos.app;

/** Port for sending messages on WhatsApp. The real one talks to the WhatsApp Cloud API; tests use a stand-in. */
public interface WhatsAppSender {
  /** A send that did not work. {@code retryable} is true for a network problem, a timeout or the provider being busy; false when trying again cannot help. */
  class SendFailure extends Exception {
    private static final long serialVersionUID = 1L;
    private final boolean retryable;

    /** Creates the failure; the message is safe to show the admin (never carries the access token). */
    public SendFailure(String message, boolean retryable) {
      super(message);
      this.retryable = retryable;
    }

    /** Whether a later try may succeed. */
    public boolean retryable() { return retryable; }
  }

  /**
   * Sends the bill message to one customer.
   * @param mobile the 10-digit Indian mobile number (the sender adds the country code)
   * @param shopName value {{1}} of the template
   * @param invoiceNo value {{2}}
   * @param amount value {{3}}, such as {@code Rs 250.00}
   * @param link value {{4}}, the public link to the bill; null sends only the first three values
   * @return the provider's message id
   * @throws SendFailure when it could not be sent
   */
  String sendBill(String mobile, String shopName, String invoiceNo, String amount, String link) throws SendFailure;

  /**
   * Sends an approved template message to one customer.
   * @param mobile the 10-digit Indian mobile number
   * @param template name of the template
   * @param values its body values in order
   * @return the provider's message id
   * @throws SendFailure when it could not be sent
   */
  String sendTemplate(String mobile, String template, java.util.List<String> values) throws SendFailure;

  /**
   * Asks WhatsApp about the configured sending number, without sending anything.
   * @return the name and number customers see
   * @throws SendFailure when the phone number id or the access token does not work
   */
  String checkNumber() throws SendFailure;
}
