package com.citylens;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.citylens.dto.Result;
import com.citylens.dto.UserDTO;
import com.citylens.entity.Blog;
import com.citylens.entity.User;
import com.citylens.service.IBlogService;
import com.citylens.service.IUserService;
import com.citylens.utils.UserHolder;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/** 列表中的头像和昵称属于笔记作者，点赞状态取决于当前读者。 */
@SpringBootTest(properties = "citylens.reliability.scheduling-enabled=false")
@Transactional
class BlogListIntegrationTest {
  @Autowired private JdbcTemplate jdbc;
  @Autowired private IUserService users;
  @Autowired private IBlogService blogs;

  private long shopId;
  private User author;
  private User reader;
  private long firstId;
  private long secondId;

  @BeforeEach
  void prepare() {
    assertEquals(
        "citylens_optimization_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
    shopId = ThreadLocalRandom.current().nextLong(700_000_000_000L, 900_000_000_000L);
    author = createUser("晚风", "/author.png");
    reader = createUser("晴空", "/reader.png");
    firstId = createBlog(author, "露台夜景", 1);
    secondId = createBlog(reader, "周末早午餐", 0);
    jdbc.update("INSERT INTO tb_blog_like(blog_id,user_id) VALUES(?,?)", firstId, reader.getId());
  }

  private User createUser(String nickname, String icon) {
    String phone = "t" + ThreadLocalRandom.current().nextLong(1_000_000_000L, 10_000_000_000L);
    User user = new User().setPhone(phone).setNickName(nickname).setIcon(icon);
    assertTrue(users.save(user));
    return user;
  }

  private long createBlog(User user, String title, int liked) {
    Blog blog =
        new Blog()
            .setUserId(user.getId())
            .setShopId(shopId)
            .setTitle(title)
            .setImages("")
            .setContent("探店记录")
            .setLiked(liked)
            .setComments(0);
    assertTrue(blogs.save(blog));
    return blog.getId();
  }

  private void login(User user) {
    UserDTO current = new UserDTO();
    current.setId(user.getId());
    UserHolder.saveUser(current);
  }

  @AfterEach
  void logout() {
    UserHolder.removeUser();
  }

  @Test
  void profileListsReflectWhoIsViewingTheSamePost() {
    login(author);
    List<Blog> mine = records(blogs.queryMyBlog(1));
    assertEquals(1, mine.size());
    assertPost(mine, firstId, author, false);

    login(reader);
    List<Blog> byAuthor = records(blogs.queryBlogByUserId(1, author.getId()));
    assertEquals(1, byAuthor.size());
    assertPost(byAuthor, firstId, author, true);
  }

  @Test
  void shopListsKeepEachAuthorAndLikeSeparateAndPreserveTotals() {
    login(reader);
    Result<?> shop = blogs.queryBlogByShop(shopId, 1);
    List<Blog> posts = records(shop);
    assertEquals(2L, shop.getTotal());
    assertEquals(2, posts.size());
    assertPost(posts, firstId, author, true);
    assertPost(posts, secondId, reader, false);

    Result<?> matches = blogs.searchBlogEvidence(shopId, "露台", 1);
    List<Blog> filtered = records(matches);
    assertEquals(1L, matches.getTotal());
    assertEquals(1, filtered.size());
    assertPost(filtered, firstId, author, true);
  }

  @Test
  void anonymousReadersSeeAuthorsWithoutOtherReadersLikes() {
    logout();
    assertPost(records(blogs.queryBlogByShop(shopId, 1)), firstId, author, false);
    assertPost(records(blogs.searchBlogEvidence(shopId, "露台", 1)), firstId, author, false);
    assertTrue(records(blogs.searchBlogEvidence(shopId, "无匹配", 1)).isEmpty());
  }

  private List<Blog> records(Result<?> result) {
    assertTrue(result.getSuccess(), result.getErrorMsg());
    return ((List<?>) result.getData()).stream().map(Blog.class::cast).toList();
  }

  private void assertPost(List<Blog> posts, long id, User expectedAuthor, boolean liked) {
    Blog post = posts.stream().filter(blog -> blog.getId() == id).findFirst().orElseThrow();
    assertEquals(expectedAuthor.getId(), post.getUserId());
    assertEquals(expectedAuthor.getNickName(), post.getName());
    assertEquals(expectedAuthor.getIcon(), post.getIcon());
    assertEquals(Boolean.valueOf(liked), post.getIsLike());
  }
}
