package com.finflow.studio.auth;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import java.time.Instant;
import java.util.UUID;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:account-lifecycle;MODE=PostgreSQL;DB_CLOSE_DELAY=-1","finflow.auth.enabled=true","finflow.storage.root=./target/account-lifecycle"})
class AccountLifecycleTest {
 @Autowired FixedAccountService accounts;
 @Autowired SessionTokenService tokens;
 @Autowired JdbcClient jdbc;
 String username(){return "u"+UUID.randomUUID().toString().replace("-","");}
 String create(String name){try(var ignored=ActorContext.bind("default")){var invite=accounts.invite(name,false);assertThat(accounts.accept(invite.token(),"long-private-password")).isEqualTo(name);return invite.token();}}
 @Test void invitationIsSingleUseAndPasswordsAreHashed() {
  var name=username();var invitation=create(name);
  assertThat(accounts.authenticate(name,"long-private-password")).isTrue();
  assertThat(accounts.authenticate(name,"wrong-password")).isFalse();
  var hash=jdbc.sql("select password_hash from user_account where username=:name").param("name",name).query(String.class).single();
  assertThat(hash).startsWith("pbkdf2-sha256$").doesNotContain("long-private-password");
  assertThatThrownBy(()->accounts.accept(invitation,"another-password")).hasMessageContaining("已使用");
  try(var ignored=ActorContext.bind(name)){assertThatThrownBy(()->accounts.invite(username(),false)).isInstanceOf(AccessDeniedException.class);}
 }
 @Test void passwordChangeDisableAndResetInvalidateOldSessions() {
  var name=username();create(name);var old=tokens.issue(name);
  try(var ignored=ActorContext.bind(name)){accounts.changePassword("long-private-password","new-private-password");}
  assertThatThrownBy(()->tokens.verify(old)).isInstanceOf(SecurityException.class);
  var changed=tokens.issue(name);
  try(var ignored=ActorContext.bind("default")){
   var reset=accounts.invite(name,true);accounts.accept(reset.token(),"reset-private-password");
   assertThatThrownBy(()->tokens.verify(changed)).isInstanceOf(SecurityException.class);
   var latest=tokens.issue(name);accounts.setEnabled(name,false);
   assertThatThrownBy(()->tokens.verify(latest)).isInstanceOf(SecurityException.class);
   assertThat(accounts.authenticate(name,"reset-private-password")).isFalse();
   accounts.setEnabled(name,true);assertThat(accounts.authenticate(name,"reset-private-password")).isTrue();
   assertThatThrownBy(()->tokens.verify(latest)).isInstanceOf(SecurityException.class);
   assertThatThrownBy(()->accounts.setEnabled("default",false)).hasMessageContaining("当前管理账号");
  }
 }
 @Test void expiredInviteAndReissuedLinksCannotBeUsed() {
  var name=username();try(var ignored=ActorContext.bind("default")){
   var old=accounts.invite(name,false);var current=accounts.invite(name,false);
   assertThatThrownBy(()->accounts.accept(old.token(),"long-private-password")).hasMessageContaining("已使用");
   jdbc.sql("update account_invitation set expires_at=:now where username=:name").param("now",Instant.now().minusSeconds(1)).param("name",name).update();
   assertThatThrownBy(()->accounts.accept(current.token(),"long-private-password")).hasMessageContaining("过期");
  }
 }
 @Test void throttleBoundsRepeatedGuesses() { var throttle=new LoginThrottle();var first=throttle.check("client","user");for(int i=1;i<10;i++)throttle.check("client","user");assertThatThrownBy(()->throttle.check("client","user")).isInstanceOf(RateLimitException.class);first.success();throttle.check("client","user"); }
}
